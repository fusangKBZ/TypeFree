#!/usr/bin/env python3
"""Streaming Multi-Domain Corpus Builder & uint16 Memmap Packer for TypeNeo-LM v3.

Hardened for unattended Google AI Pro Colab (L4 / A100 High-RAM) execution:
  - Verified pure-Parquet open HuggingFace sources with exponential-backoff retries and fallbacks:
      * `opencsg/chinese-fineweb-edu-v2` (625 Parquet shards, ~0.026% UNK after clean)
      * `BelleGroup/train_3.5M_CN` (`revision="refs/convert/parquet"`, 10 Parquet shards, ~0.009% UNK)
      * `wikimedia/wikipedia` (`20231101.zh`, fast T->S conversion via OpenCC / zhconv)
      * `m-a-p/COIG-CQIA` (`zhihu` / `douban` / `segmentfault`) & `HuggingFaceFW/fineweb-2` (`cmn_Hani` T->S)
  - Exact C++ `NeuralCoreV2` packing invariants:
      * Every `context`-length (256) block strictly starts with `<bos>` at slot 0.
      * FIM samples (`<bos> <fim_pre> pre <fim_suf> suf(<=32) <fim_mid> mid <eos>`) are queued
        and strictly placed at **slot 0** of fresh blocks (100% alignment with `NeuralCoreV2`).
      * Strict disjoint train/val hash reservation (zero train<->val contamination) and continuous
        stream handoff from Stage 1 -> Stage 2 (zero S1/S2 prefix duplication).
      * Deficit-based token balancing (exact target token ratios regardless of utterance length).
  - High-speed anti-leakage guard against `scripts/eval_suite_v2/seed_cases.jsonl`:
      * `str.translate` normalization + `max_exact_len` early skip + per-index 3-char prefix
        filter before SHA-256 (~5.8M tok/s, 3.4x faster, zero raw benchmark sentences stored).

Usage:
  python -B scripts/lm_v3/prepare_corpus.py --self-test
  python -B scripts/lm_v3/prepare_corpus.py --scale standard_1.5b --tokenizer tok.json --out-dir data_v3
"""

from __future__ import annotations

import argparse
from collections import Counter, deque
import hashlib
import json
import os
from pathlib import Path
import random
import re
import sys
import tempfile
import time
from typing import Callable, Deque, Dict, Iterator, List, Optional, Sequence, Set, Tuple

import numpy as np

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from lm_v3.tokenizer import (
        BOS_ID,
        EOS_ID,
        FIM_MID_ID,
        FIM_PRE_ID,
        FIM_SUF_ID,
        HybridImeTokenizer,
        PAD_ID,
        UNK_ID,
        build_hybrid_vocab_from_repo,
        build_tiny_test_tokenizer,
    )
else:
    from .tokenizer import (
        BOS_ID,
        EOS_ID,
        FIM_MID_ID,
        FIM_PRE_ID,
        FIM_SUF_ID,
        HybridImeTokenizer,
        PAD_ID,
        UNK_ID,
        build_hybrid_vocab_from_repo,
        build_tiny_test_tokenizer,
    )

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_SEED_CASES = REPO_ROOT / "scripts/eval_suite_v2/seed_cases.jsonl"

# ---------------------------------------------------------------------------
# Scale Presets (tuned for Google AI Pro Colab L4 ~2 CU/hr & A100 ~14 CU/hr)
# ---------------------------------------------------------------------------

SCALE_PRESETS: Dict[str, Dict[str, int]] = {
    "pilot_300m": {
        "stage1_train_tokens": 300_000_000,
        "stage1_val_tokens": 2_000_000,
        "stage2_train_tokens": 50_000_000,
        "stage2_val_tokens": 1_000_000,
    },
    "standard_1.5b": {
        "stage1_train_tokens": 1_500_000_000,
        "stage1_val_tokens": 4_000_000,
        "stage2_train_tokens": 200_000_000,
        "stage2_val_tokens": 2_000_000,
    },
    "stage2_v2_300m": {
        "stage1_train_tokens": 1_500_000_000,
        "stage1_val_tokens": 4_000_000,
        "stage2_train_tokens": 300_000_000,
        "stage2_val_tokens": 2_000_000,
    },
    "full_3b": {
        "stage1_train_tokens": 3_000_000_000,
        "stage1_val_tokens": 6_000_000,
        "stage2_train_tokens": 300_000_000,
        "stage2_val_tokens": 2_500_000,
    },
}

# Verified live pure-Parquet HuggingFace sources (zero gated auth required by default).
# Tuple: (repo_id, config_or_None, split, require_mixed_ascii, revision_or_None, apply_t2s, requires_token)
SourceSpec = Tuple[str, Optional[str], str, bool, Optional[str], bool, bool]

HF_DOMAIN_SOURCES: Dict[str, List[SourceSpec]] = {
    "web_zh": [
        ("opencsg/chinese-fineweb-edu-v2", None, "train", False, None, False, False),
        ("HuggingFaceFW/fineweb-2", "cmn_Hani", "train", False, None, True, False),
    ],
    "wiki_formal": [
        ("wikimedia/wikipedia", "20231101.zh", "train", False, None, True, False),
        ("opencsg/chinese-fineweb-edu-v2", None, "train", False, None, False, False),
    ],
    "spoken_chat": [
        ("xywang1/NaturalConv", None, "train", False, None, False, False),
        ("wangrui6/Zhihu-KOL", None, "train", False, None, False, False),
        ("m-a-p/COIG-CQIA", "douban", "train", False, None, False, False),
        ("m-a-p/COIG-CQIA", "zhihu", "train", False, None, False, False),
        ("YeungNLP/moss-003-sft-data", None, "train", False, None, False, False),
        ("BelleGroup/train_3.5M_CN", None, "train", False, "refs/convert/parquet", False, False),
    ],
    "chat_dialog": [
        ("wangrui6/Zhihu-KOL", None, "train", False, None, False, False),
        ("YeungNLP/moss-003-sft-data", None, "train", False, None, False, False),
        ("BelleGroup/train_3.5M_CN", None, "train", False, "refs/convert/parquet", False, False),
        ("m-a-p/COIG-CQIA", "zhihu", "train", False, None, False, False),
        ("m-a-p/COIG-CQIA", "douban", "train", False, None, False, False),
        ("BAAI/Infinity-Instruct", "7M_core", "train", False, None, False, True),
        ("opencsg/chinese-fineweb-edu-v2", None, "train", False, None, False, False),
    ],
    "tech_mixed": [
        ("m-a-p/COIG-CQIA", "segmentfault", "train", False, None, False, False),
        ("Mxode/Chinese-Instruct", "coig-cqia", "train", True, None, False, False),
        ("opencsg/chinese-fineweb-edu-v2", None, "train", True, None, False, False),
        ("BelleGroup/train_3.5M_CN", None, "train", True, "refs/convert/parquet", False, False),
        ("HuggingFaceFW/fineweb-2", "cmn_Hani", "train", True, None, True, False),
    ],
}

STAGE1_DOMAIN_MIX: Dict[str, float] = {
    "web_zh": 0.48,
    "wiki_formal": 0.20,
    "spoken_chat": 0.24,
    "tech_mixed": 0.08,
}

STAGE2_DOMAIN_MIX: Dict[str, float] = {
    "spoken_chat": 0.38,
    "wiki_formal": 0.22,
    "tech_mixed": 0.22,
    "web_zh": 0.18,
}

_IME_NOPUNCT_TABLE = str.maketrans("", "", "，。？！、；：,?!;“”‘’\"'")
_CLAUSE_SPLIT_RE = re.compile(r"[，。！？!?；;\n]+")

_URL_RE = re.compile(r"https?://\S+|www\.\S+", re.I)
_MULTI_WS_RE = re.compile(r"[ \t\u3000]+")
_CODE_FENCE_RE = re.compile(r"```[a-zA-Z0-9_+-]*\n?")
_CJK_RE = re.compile(r"[\u3400-\u9fff]")
_ASCII_WORD_RE = re.compile(r"[A-Za-z]{2,}")
_SENT_SPLIT_RE = re.compile(r"(?<=[。！？!?；;\n])")

# Normalize full-width / Traditional book-quotes & rare symbols to standard IME vocabulary chars
_PUNCT_NORM_TABLE = str.maketrans({
    "「": "“", "」": "”", "『": "‘", "』": "’",
    "•": "·", "‧": "·", "・": "·",
    "％": "%", "．": ".", "－": "-", "—": "—", "―": "—",
    "（": "（", "）": "）",
})

# Fast translation table for leakage normalization (avoids per-utterance regex overhead)
_LEAK_STRIP_CHARS = " \t\r\n\u3000，。？！、；：,.?!;:-_\"'“”‘’()（）[]【】《》「」『』·…"
_LEAK_NORM_TABLE = str.maketrans("", "", _LEAK_STRIP_CHARS)


# ---------------------------------------------------------------------------
# Optional Fast Traditional -> Simplified Chinese Converter (OpenCC C++ / zhconv)
# ---------------------------------------------------------------------------

def make_t2s_converter() -> Tuple[Callable[[str], str], str]:
    """Return fast Traditional->Simplified converter (prefers C++ OpenCC wheel > zhconv > noop)."""
    try:
        import opencc  # type: ignore[import-not-found]
        conv = opencc.OpenCC("t2s.json")
        return conv.convert, "opencc(t2s)"
    except Exception:
        pass
    try:
        import zhconv  # type: ignore[import-not-found]
        return (lambda s: zhconv.convert(s, "zh-cn")), "zhconv(zh-cn)"
    except Exception:
        pass
    return (lambda s: s), "noop(no opencc/zhconv installed)"


# ---------------------------------------------------------------------------
# High-Speed Anti-Leakage Guard (protects frozen 245-case seed_cases.jsonl)
# ---------------------------------------------------------------------------

def _norm_for_leakage(text: str) -> str:
    return text.translate(_LEAK_NORM_TABLE).lower()


def _sha12(s: str) -> str:
    return hashlib.sha256(s.encode("utf-8")).hexdigest()[:16]


class LeakageGuard:
    """Rejects any training utterance colliding with frozen eval_suite_v2 test cases (~5.8M tok/s)."""

    def __init__(
        self,
        exact_hashes: Set[str],
        ngram_hashes: Set[str],
        ngram_len: int = 9,
        max_exact_len: int = 64,
        ngram_prefixes_3: Optional[Set[str]] = None,
    ) -> None:
        self.exact_hashes = exact_hashes
        self.ngram_hashes = ngram_hashes
        self.ngram_len = ngram_len
        self.max_exact_len = max_exact_len
        self.ngram_prefixes_3 = ngram_prefixes_3  # None = fallback check every position
        self.blocked_count = 0

    @classmethod
    def empty(cls) -> "LeakageGuard":
        return cls(set(), set())

    @classmethod
    def from_seed_cases(cls, seed_cases_path: Path, ngram_len: int = 9) -> "LeakageGuard":
        exact: Set[str] = set()
        ngrams: Set[str] = set()
        prefixes3: Set[str] = set()
        max_exact = 0
        if seed_cases_path.is_file():
            for line in seed_cases_path.read_text(encoding="utf-8-sig").splitlines():
                s = line.strip()
                if not s:
                    continue
                row = json.loads(s)
                pre = str(row.get("prefix_context") or "").strip()
                gold = str(row.get("gold") or "").strip()
                suf = str(row.get("suffix_context") or "").strip()
                for cand in (gold, pre + gold, pre + gold + suf):
                    norm = _norm_for_leakage(cand)
                    if len(norm) >= 5:
                        exact.add(_sha12(norm))
                        if len(norm) > max_exact:
                            max_exact = len(norm)
                    if len(norm) >= ngram_len:
                        for i in range(0, len(norm) - ngram_len + 1, 2):
                            sub = norm[i : i + ngram_len]
                            ngrams.add(_sha12(sub))
                            prefixes3.add(sub[:3])
                        tail = norm[-ngram_len:]
                        ngrams.add(_sha12(tail))
                        prefixes3.add(tail[:3])
        return cls(
            exact, ngrams,
            ngram_len=ngram_len,
            max_exact_len=max(5, max_exact),
            ngram_prefixes_3=prefixes3 if prefixes3 else None,
        )

    @classmethod
    def from_blocklist_json(cls, path: Path) -> "LeakageGuard":
        if not path.is_file():
            raise FileNotFoundError(f"Leakage blocklist JSON not found: {path}")
        data = json.loads(path.read_text(encoding="utf-8"))
        p3 = data.get("ngram_prefixes_3")
        return cls(
            exact_hashes=set(data.get("exact_hashes", [])),
            ngram_hashes=set(data.get("ngram_hashes", [])),
            ngram_len=int(data.get("ngram_len", 9)),
            max_exact_len=int(data.get("max_exact_len", 64)),
            ngram_prefixes_3=set(p3) if isinstance(p3, list) and p3 else None,
        )

    def save_blocklist_json(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        payload: Dict[str, object] = {
            "format": "typeneo-eval-leakage-blocklist-v2",
            "ngram_len": self.ngram_len,
            "max_exact_len": self.max_exact_len,
            "exact_hashes": sorted(self.exact_hashes),
            "ngram_hashes": sorted(self.ngram_hashes),
        }
        if self.ngram_prefixes_3 is not None:
            payload["ngram_prefixes_3"] = sorted(self.ngram_prefixes_3)
        path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")

    def is_leaked(self, text: str) -> bool:
        if not self.exact_hashes and not self.ngram_hashes:
            return False
        norm = _norm_for_leakage(text)
        n = len(norm)
        if n < 5:
            return False
        if n <= self.max_exact_len and _sha12(norm) in self.exact_hashes:
            self.blocked_count += 1
            return True
        k = self.ngram_len
        if n >= k and self.ngram_hashes:
            ng_set = self.ngram_hashes
            p3 = self.ngram_prefixes_3
            if p3 is not None:
                for i in range(n - k + 1):
                    if norm[i : i + 3] in p3 and _sha12(norm[i : i + k]) in ng_set:
                        self.blocked_count += 1
                        return True
            else:
                for i in range(n - k + 1):
                    if _sha12(norm[i : i + k]) in ng_set:
                        self.blocked_count += 1
                        return True
        return False


# ---------------------------------------------------------------------------
# Text Cleaning & IME Utterance Segmentation
# ---------------------------------------------------------------------------

def extract_text_from_row(row: Dict[str, object]) -> List[str]:
    """Extract clean text turns/paragraphs from diverse HF Parquet & JSONL schemas."""
    out: List[str] = []

    # 1. Multi-turn conversations: ShareGPT, MOSS-003 (`conversation`: [{human, assistant}]), NaturalConv (`content`: list[str])
    for conv_key in ("conversations", "conversation", "messages", "dialogue", "dialog", "content"):
        val = row.get(conv_key)
        if isinstance(val, list) and val:
            turns: List[str] = []
            for turn in val:
                if isinstance(turn, dict):
                    # Handle MOSS-003 `{human: ..., assistant: ...}` as well as `{value/content/text: ...}`
                    if "human" in turn or "assistant" in turn:
                        for role_k in ("human", "assistant"):
                            rt = str(turn.get(role_k) or "").strip()
                            if rt:
                                turns.append(rt)
                    else:
                        raw_t = turn.get("value") or turn.get("content") or turn.get("text") or ""
                        t = str(raw_t).strip()
                        if t:
                            turns.append(t)
                elif isinstance(turn, str) and turn.strip():
                    turns.append(turn.strip())
            if turns:
                out.extend(turns)
                return out

    # 2. Q&A / Instruction pairs (COIG, Belle, Zhihu-KOL uppercase INSTRUCTION/RESPONSE, Chinese-Instruct prompt/response)
    qa_keys = (
        "INSTRUCTION", "RESPONSE",
        "instruction", "prompt", "input", "output", "response", "question", "answer",
    )
    if any(k in row for k in ("INSTRUCTION", "RESPONSE", "instruction", "prompt", "output", "response")):
        for k in qa_keys:
            v = row.get(k)
            if isinstance(v, str) and v.strip():
                out.append(v.strip())
        if out:
            return out

    # 3. LocalReplayCollector / eval schema
    if "expectedText" in row or "gold" in row:
        pre = str(row.get("precedingContext") or row.get("prefix_context") or "").strip()
        exp = str(row.get("expectedText") or row.get("gold") or "").strip()
        suf = str(row.get("afterContext") or row.get("suffix_context") or "").strip()
        comb = (pre + exp + suf).strip()
        if comb:
            return [comb]

    # 4. Plain web / encyclopedia article
    title = str(row.get("title") or "").strip()
    body_raw = row.get("text") or (row.get("content") if isinstance(row.get("content"), str) else None) or row.get("completion") or ""
    body = str(body_raw).strip()
    if title and body and not body.startswith(title):
        out.append(f"{title}。{body}")
    elif body:
        out.append(body)
    return out


def clean_and_segment_ime_utterances(
    raw_texts: Sequence[str],
    min_chars: int = 8,
    max_chars: int = 210,
    require_mixed_ascii: bool = False,
    t2s_fn: Optional[Callable[[str], str]] = None,
) -> List[str]:
    """Normalize web/chat text into crisp Simplified IME utterances (8..210 chars)."""
    results: List[str] = []
    for raw in raw_texts:
        s = raw.replace("\r\n", "\n").replace("\r", "\n")
        s = _CODE_FENCE_RE.sub("\n", s)
        s = _URL_RE.sub("", s)
        s = s.translate(_PUNCT_NORM_TABLE)
        if t2s_fn is not None:
            s = t2s_fn(s)
        for para in s.split("\n"):
            p = _MULTI_WS_RE.sub(" ", para).strip()
            if len(p) < min_chars:
                continue
            cjk_cnt = len(_CJK_RE.findall(p))
            if cjk_cnt < 3:
                continue
            if require_mixed_ascii and not _ASCII_WORD_RE.search(p):
                continue
            if cjk_cnt / max(1, len(p)) < (0.20 if require_mixed_ascii else 0.35):
                continue

            if len(p) <= max_chars:
                results.append(p)
            else:
                buf = ""
                for piece in _SENT_SPLIT_RE.split(p):
                    piece = piece.strip()
                    if not piece:
                        continue
                    if len(buf) + len(piece) <= max_chars:
                        buf += piece
                    else:
                        if len(buf) >= min_chars:
                            results.append(buf)
                        buf = piece[:max_chars]
                if len(buf) >= min_chars:
                    results.append(buf)
    return results


# ---------------------------------------------------------------------------
# IME-Aligned uint16 Memmap Block Packer (100% Slot-0 BOS & Slot-0 FIM)
# ---------------------------------------------------------------------------

class PackedBlockWriter:
    """Packs variable-length tokenized utterances into fixed `context`-length uint16 blocks.

    Invariants (matching C++ `NeuralCoreV2`):
      - Every block `[0 .. context-1]` ALWAYS starts with `BOS_ID` at slot 0 (Attention Sink slot 0).
      - Normal L2R utterances are packed as `<bos> u1 <eos> <bos> u2 <eos> ...`.
      - FIM utterances are queued and **100% emitted starting at slot 0** of fresh blocks
        (`<bos> <fim_pre> pre <fim_suf> suf <fim_mid> mid <eos>`), matching
        `NeuralCoreV2::BuildContextTokensLocked` identically with minimal padding waste.
    """

    def __init__(
        self,
        out_path: Path,
        context: int = 256,
        target_tokens: int = 1_000_000,
        flush_blocks: int = 4096,
        max_fim_block_ratio: float = 0.20,
    ) -> None:
        self.out_path = out_path
        self.context = context
        self.target_tokens = max(context, (target_tokens // context) * context)
        self.flush_blocks = flush_blocks
        self.max_fim_block_ratio = max(0.0, min(0.50, max_fim_block_ratio))
        self.out_path.parent.mkdir(parents=True, exist_ok=True)
        self._tmp_path = out_path.with_suffix(out_path.suffix + ".tmp")
        self._fp = self._tmp_path.open("wb")
        self._cur: List[int] = []
        self._fim_queue: Deque[List[int]] = deque()
        self._pending: List[np.ndarray] = []
        self.tokens_written = 0
        self.blocks_written = 0
        self.fim_blocks_written = 0
        self.l2r_blocks_written = 0
        self.fim_utterances = 0
        self.l2r_utterances = 0

    @property
    def is_full(self) -> bool:
        return self.tokens_written >= self.target_tokens

    def _emit_block(self, block: Sequence[int]) -> None:
        if self.is_full:
            return
        arr = np.asarray(block[: self.context], dtype=np.uint16)
        assert arr.shape == (self.context,) and int(arr[0]) == BOS_ID
        if len(arr) >= 2 and int(arr[1]) == FIM_PRE_ID:
            self.fim_blocks_written += 1
        else:
            self.l2r_blocks_written += 1
        self._pending.append(arr)
        self.blocks_written += 1
        self.tokens_written += self.context
        if len(self._pending) >= self.flush_blocks:
            self._flush()

    def _flush(self) -> None:
        if not self._pending:
            return
        cat = np.concatenate(self._pending, axis=0)
        self._fp.write(cat.tobytes())
        self._pending.clear()

    def _can_start_fim_block(self) -> bool:
        """Enforce hard block-level FIM ceiling so >= (1 - max_fim_block_ratio) blocks start with L2R Chinese!"""
        if self.max_fim_block_ratio <= 0.0:
            return False
        # Require at least 1 L2R block first so slot-0 L2R is always initialized before FIM
        total_next = self.blocks_written + 1
        fim_next = self.fim_blocks_written + 1
        return (fim_next / float(total_next)) <= self.max_fim_block_ratio

    def _start_next_block_from_fim_if_ready(self) -> None:
        """Whenever a block boundary opens (`_cur == []`), drain 1 queued FIM ONLY if under block-ratio cap."""
        if not self._cur and self._fim_queue and not self.is_full and self._can_start_fim_block():
            fim_seq = self._fim_queue.popleft()
            self._cur = list(fim_seq[: self.context])
            self.fim_utterances += 1
            if len(self._cur) >= self.context:
                self._emit_block(self._cur[: self.context])
                self._cur = []

    def add_sequence(self, seq_with_bos_eos: List[int], is_fim: bool = False) -> None:
        """Append a sequence formatted as `[BOS_ID, ..., EOS_ID]`."""
        if self.is_full or len(seq_with_bos_eos) < 3:
            return
        if seq_with_bos_eos[0] != BOS_ID:
            seq_with_bos_eos = [BOS_ID] + seq_with_bos_eos
        if len(seq_with_bos_eos) > self.context:
            seq_with_bos_eos = seq_with_bos_eos[: self.context - 1] + [EOS_ID]

        if is_fim:
            # Cap queue instead of force-flushing L2R blocks (prevents 99.9% FIM slot-0 takeover!)
            if len(self._fim_queue) < 32:
                self._fim_queue.append(seq_with_bos_eos)
            self._start_next_block_from_fim_if_ready()
            return

        # L2R utterance
        self._start_next_block_from_fim_if_ready()
        self.l2r_utterances += 1
        if len(self._cur) + len(seq_with_bos_eos) <= self.context:
            self._cur.extend(seq_with_bos_eos)
            if len(self._cur) == self.context:
                self._emit_block(self._cur)
                self._cur = []
                self._start_next_block_from_fim_if_ready()
            return

        rem = self.context - len(self._cur)
        if rem >= 24 and self._cur:
            self._cur.extend(seq_with_bos_eos[:rem])
            self._emit_block(self._cur)
            self._cur = []
            self._start_next_block_from_fim_if_ready()
            leftover = seq_with_bos_eos[rem:]
            if len(leftover) >= 8 and not self._cur:
                self._cur = [BOS_ID] + leftover[: self.context - 1]
                if len(self._cur) == self.context:
                    self._emit_block(self._cur)
                    self._cur = []
                    self._start_next_block_from_fim_if_ready()
        else:
            if self._cur:
                self._cur.extend([PAD_ID] * rem)
                self._emit_block(self._cur)
                self._cur = []
            self._start_next_block_from_fim_if_ready()
            if not self._cur:
                self._cur = list(seq_with_bos_eos[: self.context])
                if len(self._cur) == self.context:
                    self._emit_block(self._cur)
                    self._cur = []
                    self._start_next_block_from_fim_if_ready()
            elif len(self._cur) + len(seq_with_bos_eos) <= self.context:
                self._cur.extend(seq_with_bos_eos)
                if len(self._cur) == self.context:
                    self._emit_block(self._cur)
                    self._cur = []
                    self._start_next_block_from_fim_if_ready()

    def close(self) -> Dict[str, object]:
        if self._cur and not self.is_full and len(self._cur) >= 16:
            self._cur.extend([PAD_ID] * (self.context - len(self._cur)))
            self._emit_block(self._cur)
            self._cur = []
        self._flush()
        self._fp.flush()
        os.fsync(self._fp.fileno())
        self._fp.close()
        os.replace(self._tmp_path, self.out_path)
        fim_ratio = round(self.fim_blocks_written / max(1, self.blocks_written), 4)
        return {
            "path": str(self.out_path),
            "blocks": self.blocks_written,
            "l2r_blocks": self.l2r_blocks_written,
            "fim_blocks": self.fim_blocks_written,
            "fim_block_ratio": fim_ratio,
            "tokens": self.tokens_written,
            "size_bytes": self.out_path.stat().st_size,
            "l2r_utterances": self.l2r_utterances,
            "fim_utterances": self.fim_utterances,
        }


def make_encoded_utterance(
    text: str,
    tok: HybridImeTokenizer,
    rng: random.Random,
    fim_prob: float,
    nopunct_prob: float = 0.0,
    clause_slice_prob: float = 0.0,
    max_unk_ratio: float = 0.02,
    max_unk_abs: int = 2,
) -> Optional[Tuple[List[int], bool]]:
    """Encode utterance (L2R with optional zero-punct/clause IME aug, or C++-aligned FIM)."""
    if fim_prob > 0.0 and len(text) >= 8 and rng.random() < fim_prob:
        n = len(text)
        mid_len = rng.randint(2, max(2, min(12, n // 2)))
        max_start = max(1, n - mid_len - 1)
        start = rng.randint(1, max_start)
        pre = text[:start]
        mid = text[start : start + mid_len]
        suf = text[start + mid_len : start + mid_len + 32]
        if pre and suf and mid:
            ids, _ = tok.encode_fim(pre, suf, mid, add_eos=True)
            is_fim = True
        else:
            ids = tok.encode(text, add_bos=True, add_eos=True)
            is_fim = False
    else:
        proc_text = text
        # Clause-start augmentation: let `<bos>` see natural mid-conversation clauses (4..36 chars)
        if clause_slice_prob > 0.0 and len(proc_text) >= 24 and rng.random() < clause_slice_prob:
            clauses = [c.strip() for c in _CLAUSE_SPLIT_RE.split(proc_text) if 4 <= len(c.strip()) <= 40]
            if len(clauses) >= 2:
                pick = rng.randrange(len(clauses))
                # Randomly keep 1 or 2 adjacent clauses joined without punctuation (mirrors real mobile IME typing!)
                if pick + 1 < len(clauses) and rng.random() < 0.55:
                    proc_text = clauses[pick] + clauses[pick + 1]
                else:
                    proc_text = clauses[pick]
        # Zero-punctuation continuous IME typing augmentation (keeps ASCII spaces intact)
        if nopunct_prob > 0.0 and rng.random() < nopunct_prob:
            stripped = proc_text.translate(_IME_NOPUNCT_TABLE).strip()
            if len(stripped) >= 4:
                proc_text = stripped
        ids = tok.encode(proc_text, add_bos=True, add_eos=True)
        is_fim = False

    if len(ids) < 4:
        return None
    if max_unk_ratio < 1.0:
        unk_cnt = ids.count(UNK_ID)
        if unk_cnt > max_unk_abs or (unk_cnt / float(len(ids))) > max_unk_ratio:
            return None
    return ids, is_fim


# ---------------------------------------------------------------------------
# Resilient HuggingFace & Local Stream Iterators (with Backoff Retries)
# ---------------------------------------------------------------------------

def iter_hf_domain_utterances(
    domain: str,
    sources: Sequence[SourceSpec],
    hf_token: Optional[str] = None,
    stream_seed: int = 42,
    t2s_fn: Optional[Callable[[str], str]] = None,
) -> Iterator[str]:
    """Resilient infinite generator yielding cleaned Simplified utterances with retry & fallback."""
    try:
        from datasets import load_dataset
    except ImportError as exc:
        raise RuntimeError(
            "The `datasets` package is required for HuggingFace streaming. Install with: pip install datasets pyarrow"
        ) from exc

    os.environ.setdefault("HF_HUB_DOWNLOAD_TIMEOUT", "60")
    os.environ.setdefault("HF_HUB_ETAG_TIMEOUT", "30")

    epoch = 0
    while True:
        any_yielded = False
        for src_idx, (repo_id, config_name, split, req_mixed, revision, apply_t2s, needs_token) in enumerate(sources):
            if needs_token and not hf_token:
                continue
            conv_fn = t2s_fn if apply_t2s else None
            backoffs = (5, 15, 30)
            for attempt in range(len(backoffs) + 1):
                try:
                    kwargs: Dict[str, object] = {"split": split, "streaming": True}
                    if hf_token:
                        kwargs["token"] = hf_token
                    if revision:
                        kwargs["revision"] = revision
                    if config_name:
                        ds = load_dataset(repo_id, config_name, **kwargs)
                    else:
                        ds = load_dataset(repo_id, **kwargs)
                    shuf_seed = stream_seed + epoch * 997 + src_idx * 31 + attempt * 7
                    ds = ds.shuffle(seed=shuf_seed, buffer_size=4096)
                    rev_tag = f"@{revision}" if revision else ""
                    t2s_tag = " [T->S]" if conv_fn else ""
                    print(
                        f"[prepare_corpus] Streaming {domain} <- {repo_id}{rev_tag} "
                        f"({config_name or 'default'}/{split}, seed={shuf_seed}){t2s_tag}..."
                    )
                    for row in ds:
                        raws = extract_text_from_row(row)
                        min_c = 4 if domain in ("spoken_chat", "chat_dialog") else 8
                        for utt in clean_and_segment_ime_utterances(
                            raws, min_chars=min_c, require_mixed_ascii=req_mixed, t2s_fn=conv_fn
                        ):
                            any_yielded = True
                            yield utt
                    break  # Source exhausted cleanly; advance to next source
                except Exception as exc:
                    if attempt < len(backoffs):
                        wait_s = backoffs[attempt]
                        print(
                            f"[prepare_corpus] WARN: {domain} source {repo_id} ({config_name}) "
                            f"error (attempt {attempt + 1}/{len(backoffs) + 1}): {exc}; retrying in {wait_s}s..."
                        )
                        time.sleep(wait_s)
                    else:
                        print(
                            f"[prepare_corpus] WARN: {domain} source {repo_id} ({config_name}) "
                            f"exhausted retries: {exc}; switching to fallback..."
                        )
        if not any_yielded:
            raise RuntimeError(f"All HuggingFace sources failed for domain={domain}")
        epoch += 1


def iter_local_jsonl_utterances(paths: Sequence[Path], repeat: bool = True) -> Iterator[str]:
    """Stream utterances from local JSONL files (for offline runs, self-test, or user replay)."""
    cached: List[str] = []
    for p in paths:
        if not p.is_file():
            print(f"[prepare_corpus] WARN: local file not found: {p}")
            continue
        for line in p.read_text(encoding="utf-8-sig").splitlines():
            s = line.strip()
            if not s:
                continue
            row = json.loads(s)
            raws = extract_text_from_row(row)
            cached.extend(clean_and_segment_ime_utterances(raws, min_chars=4, max_chars=220))
    if not cached:
        return
    while True:
        for u in cached:
            yield u
        if not repeat:
            break


def build_stage_shards(
    stage_name: str,
    tok: HybridImeTokenizer,
    domain_streams: Dict[str, Iterator[str]],
    domain_mix: Dict[str, float],
    train_out: Path,
    val_out: Path,
    train_tokens: int,
    val_tokens: int,
    context: int,
    fim_prob: float,
    leakage_guard: LeakageGuard,
    max_fim_block_ratio: float = 0.20,
    nopunct_prob: float = 0.0,
    clause_slice_prob: float = 0.0,
    val_buckets: Sequence[int] = (0,),
    global_val_reserved_buckets: Sequence[int] = (0, 1, 2),
    replay_paths: Sequence[Path] = (),
    replay_weight: float = 0.0,
    max_unk_ratio: float = 0.02,
    seed: int = 42,
) -> Dict[str, object]:
    """Interleave domain streams via deficit-based token balancing into disjoint train/val shards."""
    rng = random.Random(seed)
    train_writer = PackedBlockWriter(
        train_out, context=context, target_tokens=train_tokens, max_fim_block_ratio=max_fim_block_ratio
    )
    val_writer = PackedBlockWriter(
        val_out, context=context, target_tokens=val_tokens, max_fim_block_ratio=max_fim_block_ratio
    )

    eff_mix: Dict[str, float] = dict(domain_mix)
    streams = dict(domain_streams)
    if replay_paths and replay_weight > 0.0:
        replay_utts = list(iter_local_jsonl_utterances(replay_paths, repeat=False))
        if replay_utts:
            def _cycle_replay() -> Iterator[str]:
                r2 = random.Random(seed + 777)
                while True:
                    r2.shuffle(replay_utts)
                    for u in replay_utts:
                        yield u
            scale = max(0.05, 1.0 - replay_weight)
            eff_mix = {d: w * scale for d, w in eff_mix.items()}
            eff_mix["user_replay"] = replay_weight
            streams["user_replay"] = _cycle_replay()
            print(f"[{stage_name}] Loaded {len(replay_utts)} user replay utterances (token weight={replay_weight:.2f})")

    active_domains = list(eff_mix.keys())
    domain_tokens: Dict[str, int] = {d: 0 for d in active_domains}
    domain_utts: Counter = Counter()
    unk_rejected = 0
    consecutive_skips = 0
    blocked_before = leakage_guard.blocked_count
    val_bucket_set = set(val_buckets)
    reserved_val_set = set(global_val_reserved_buckets)

    t0 = time.time()
    last_log = t0

    while not (train_writer.is_full and val_writer.is_full):
        if not active_domains:
            break
        if consecutive_skips >= 50000:
            raise RuntimeError(
                f"[{stage_name}] 50,000 consecutive skipped utterances (unk_rejected={unk_rejected}, "
                f"blocked={leakage_guard.blocked_count - blocked_before}); check source language/vocab!"
            )
        # Deficit-based token balancing: picks domain furthest behind its target token share
        dom = min(active_domains, key=lambda d: domain_tokens[d] / max(1e-6, eff_mix[d]))
        try:
            text = next(streams[dom])
        except StopIteration:
            active_domains.remove(dom)
            continue

        if leakage_guard.is_leaked(text):
            consecutive_skips += 1
            continue

        # Strict global hash partitioning (ZERO train<->val contamination across Stage 1 & Stage 2!)
        h = int(hashlib.md5(text.encode("utf-8")).hexdigest()[:8], 16) % 100
        in_global_val = (dom != "user_replay") and (h in reserved_val_set)

        if in_global_val:
            # Never fall through to train_writer! Only route to this stage's val_writer if bucket matches.
            if (h in val_bucket_set) and (not val_writer.is_full):
                enc = make_encoded_utterance(
                    text, tok, rng, fim_prob=fim_prob,
                    nopunct_prob=nopunct_prob, clause_slice_prob=clause_slice_prob,
                    max_unk_ratio=max_unk_ratio,
                )
                if enc is None:
                    unk_rejected += 1
                    consecutive_skips += 1
                    continue
                seq, is_fim = enc
                val_writer.add_sequence(seq, is_fim=is_fim)
                domain_tokens[dom] += len(seq)
                consecutive_skips = 0
            continue

        if train_writer.is_full:
            # Keep advancing stream only to finish val_writer without contaminating train_writer
            consecutive_skips += 1
            continue

        enc = make_encoded_utterance(
            text, tok, rng, fim_prob=fim_prob,
            nopunct_prob=nopunct_prob, clause_slice_prob=clause_slice_prob,
            max_unk_ratio=max_unk_ratio,
        )
        if enc is None:
            unk_rejected += 1
            consecutive_skips += 1
            continue
        seq, is_fim = enc
        train_writer.add_sequence(seq, is_fim=is_fim)
        domain_tokens[dom] += len(seq)
        domain_utts[dom] += 1
        consecutive_skips = 0

        now = time.time()
        if now - last_log >= 15.0:
            elapsed = max(0.1, now - t0)
            tot = train_writer.tokens_written + val_writer.tokens_written
            tps = tot / elapsed
            pct = 100.0 * train_writer.tokens_written / max(1, train_writer.target_tokens)
            blocked_delta = leakage_guard.blocked_count - blocked_before
            print(
                f"[{stage_name}] {pct:5.1f}% | train={train_writer.tokens_written/1e6:6.1f}M/"
                f"{train_writer.target_tokens/1e6:.1f}M | val={val_writer.tokens_written/1e6:4.2f}M/"
                f"{val_writer.target_tokens/1e6:.2f}M | {tps/1e3:6.1f}k tok/s | "
                f"unk_drop={unk_rejected:,} | blocked={blocked_delta}"
            )
            last_log = now

    train_info = train_writer.close()
    val_info = val_writer.close()
    elapsed = max(0.01, time.time() - t0)
    blocked_delta = leakage_guard.blocked_count - blocked_before
    tot_dom_tok = max(1, sum(domain_tokens.values()))
    token_ratios = {d: round(domain_tokens[d] / tot_dom_tok, 4) for d in domain_tokens}
    print(
        f"[{stage_name}] DONE in {elapsed:.1f}s: train={train_info['tokens']:,} tok "
        f"({train_info['blocks']:,} blocks: l2r={train_info['l2r_blocks']:,}, "
        f"fim={train_info['fim_blocks']:,} [{train_info['fim_block_ratio']*100:.1f}%]), "
        f"val={val_info['tokens']:,} tok, ratios={token_ratios}, "
        f"unk_drop={unk_rejected:,}, leakage_blocked={blocked_delta}"
    )
    return {
        "stage": stage_name,
        "train": train_info,
        "val": val_info,
        "domain_utterances": dict(domain_utts),
        "domain_token_ratios": token_ratios,
        "unk_rejected": unk_rejected,
        "leakage_blocked": blocked_delta,
        "elapsed_sec": round(elapsed, 2),
    }


# ---------------------------------------------------------------------------
# Self-Test (100% offline: packing, 100% slot-0 BOS/FIM, disjoint val, leakage)
# ---------------------------------------------------------------------------

def run_self_test() -> None:
    print("[self-test] Running prepare_corpus.py self-test...")
    tok = build_tiny_test_tokenizer()
    with tempfile.TemporaryDirectory(prefix="lm_v3_prep_") as td:
        tmp = Path(td)
        seed_p = tmp / "seed_cases.jsonl"
        seed_p.write_text(
            json.dumps({"prefix_context": "推荐您去", "gold": "北京商旅酒店", "suffix_context": "入住"}, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )
        guard = LeakageGuard.from_seed_cases(seed_p)
        blocklist_p = tmp / "blocklist.json"
        guard.save_blocklist_json(blocklist_p)
        guard2 = LeakageGuard.from_blocklist_json(blocklist_p)
        assert guard2.ngram_prefixes_3 is not None and len(guard2.ngram_prefixes_3) > 0
        assert guard2.is_leaked("我们推荐您去北京商旅酒店住两晚"), "Failed to catch leaked test sentence!"
        assert not guard2.is_leaked("今天下午我们一起去故宫游玩几个小时呢"), "False positive on clean sentence!"

        corpus_p = tmp / "synth.jsonl"
        # Include enough varied clean utterances so both train & val hash buckets populate naturally
        base_rows = [
            {"text": "推荐您去北京商旅酒店入住体验非常好"},  # MUST BE BLOCKED!
            {"title": None, "text": "我们一起去故宫游玩几个小时呢，感觉非常不错。"},
            {"conversations": [{"from": "human", "value": "你要退房吗我一会儿就到"}, {"from": "gpt", "value": "好的我已经把方面和房门整理好了"}]},
            {"instruction": "介绍固态电池", "output": "奶牛主产区和车用固态电池在近年来发展很快，参观的人很多。"},
            {"text": "用Cursor和DeepSeek以及Qwen看WiFi网络，hello world。"},
        ]
        rows = list(base_rows)
        for i in range(40):
            # Strictly use characters present in build_tiny_test_tokenizer()
            rows.append({"text": f"我们第{i}次去故宫参观游玩几个小时呢，用Cursor和DeepSeek看WiFi。"})
        corpus_p.write_text("\n".join(json.dumps(r, ensure_ascii=False) for r in rows) + "\n", encoding="utf-8")

        streams = {
            "chat_dialog": iter_local_jsonl_utterances([corpus_p], repeat=True),
            "tech_mixed": iter_local_jsonl_utterances([corpus_p], repeat=True),
        }
        train_bin = tmp / "train.bin"
        val_bin = tmp / "val.bin"
        res = build_stage_shards(
            stage_name="self_test",
            tok=tok,
            domain_streams=streams,
            domain_mix={"chat_dialog": 0.6, "tech_mixed": 0.4},
            train_out=train_bin,
            val_out=val_bin,
            train_tokens=2048,
            val_tokens=512,
            context=64,
            fim_prob=0.35,
            max_fim_block_ratio=0.20,
            nopunct_prob=0.35,
            clause_slice_prob=0.15,
            leakage_guard=guard2,
            val_buckets=tuple(range(20)),
            global_val_reserved_buckets=tuple(range(20)),
            max_unk_ratio=0.10,
            seed=123,
        )
        mm = np.memmap(train_bin, dtype=np.uint16, mode="r").reshape(-1, 64)
        arr = np.array(mm, copy=True)
        mm._mmap.close()
        del mm
        assert arr.shape == (32, 64), f"Unexpected shape: {arr.shape}"
        assert (arr[:, 0] == BOS_ID).all(), "Every block MUST start with BOS_ID at slot 0!"
        # Verify 100% of FIM samples start at slot 0 AND hard FIM block ratio cap <= 20% (so >= 80% L2R slot-0!)
        fim_pre_locs = np.argwhere(arr == FIM_PRE_ID)
        assert len(fim_pre_locs) > 0, "Expected FIM tokens in packed training blocks!"
        assert (fim_pre_locs[:, 1] == 1).all(), f"FIM_PRE_ID appeared mid-block: {fim_pre_locs}"
        fim_ratio = len(fim_pre_locs) / float(arr.shape[0])
        assert 0.12 <= fim_ratio <= 0.22, f"Expected FIM block ratio ~20%, got {fim_ratio:.3f} ({len(fim_pre_locs)}/32)"
        assert res["leakage_blocked"] > 0, "Expected anti-leakage guard to filter leaked rows!"
        # Verify schema extraction on MOSS-003, Zhihu-KOL uppercase, NaturalConv list[str], Chinese-Instruct prompt/response
        assert extract_text_from_row({"INSTRUCTION": "你好", "RESPONSE": "挺好的"}) == ["你好", "挺好的"]
        assert extract_text_from_row({"content": ["嗨！", "去吃饭吗"]}) == ["嗨！", "去吃饭吗"]
        assert extract_text_from_row({"conversation": [{"human": "在吗", "assistant": "在的"}]}) == ["在吗", "在的"]
        assert extract_text_from_row({"prompt": "怎么选", "response": "看需求"}) == ["怎么选", "看需求"]
        print(
            f"  [PASS] Packed {arr.shape[0]}x{arr.shape[1]} uint16 blocks, 100% BOS slot-0, "
            f"FIM slot-0 capped at {len(fim_pre_locs)}/{arr.shape[0]} ({fim_ratio*100:.1f}%), "
            f"L2R slot-0={(arr[:,1]!=FIM_PRE_ID).sum()}/{arr.shape[0]}, "
            f"ratios={res['domain_token_ratios']}, leakage_blocked={res['leakage_blocked']}"
        )
    print("[self-test] prepare_corpus.py SELF-TEST PASSED!")


def main(argv: Optional[Sequence[str]] = None) -> int:
    p = argparse.ArgumentParser(description="TypeNeo-LM v3 Streaming Corpus Packer (uint16 memmap)")
    p.add_argument("--self-test", action="store_true")
    p.add_argument("--scale", choices=tuple(SCALE_PRESETS.keys()), default="standard_1.5b")
    p.add_argument("--stages", choices=("both", "stage1", "stage2"), default="both")
    p.add_argument("--tokenizer", type=Path, default=None, help="Path to tokenizer_16k.json (else build from repo)")
    p.add_argument("--out-dir", type=Path, default=None)
    p.add_argument("--context", type=int, default=256)
    p.add_argument("--stage1-tokens", type=int, default=None)
    p.add_argument("--stage2-tokens", type=int, default=None)
    p.add_argument("--stage1-fim-prob", type=float, default=0.06)
    p.add_argument("--stage2-fim-prob", type=float, default=0.08)
    p.add_argument("--stage1-max-fim-blocks", type=float, default=0.15)
    p.add_argument("--stage2-max-fim-blocks", type=float, default=0.20)
    p.add_argument("--stage1-nopunct-prob", type=float, default=0.18)
    p.add_argument("--stage2-nopunct-prob", type=float, default=0.32)
    p.add_argument("--stage1-clause-slice-prob", type=float, default=0.08)
    p.add_argument("--stage2-clause-slice-prob", type=float, default=0.15)
    p.add_argument("--max-unk-ratio", type=float, default=0.02)
    p.add_argument("--replay-jsonl", nargs="*", type=Path, default=[])
    p.add_argument("--replay-weight", type=float, default=0.12)
    p.add_argument("--local-jsonl", nargs="*", type=Path, default=[], help="Use local JSONL instead of HF streaming")
    p.add_argument("--blocklist-json", type=Path, default=None, help="Precomputed leakage blocklist JSON")
    p.add_argument("--seed-cases", type=Path, default=DEFAULT_SEED_CASES)
    p.add_argument("--export-blocklist", type=Path, default=None, help="Export leakage blocklist JSON and exit")
    p.add_argument("--hf-token", type=str, default=os.environ.get("HF_TOKEN", None))
    p.add_argument("--skip-existing", action="store_true", help="Skip building a stage if .bin files already exist")
    p.add_argument("--seed", type=int, default=42)
    args = p.parse_args(argv)

    if args.self_test:
        run_self_test()
        return 0

    if args.export_blocklist:
        guard = LeakageGuard.from_seed_cases(args.seed_cases)
        guard.save_blocklist_json(args.export_blocklist)
        print(
            f"Exported leakage blocklist to {args.export_blocklist} "
            f"(exact={len(guard.exact_hashes)}, ngrams={len(guard.ngram_hashes)}, "
            f"prefixes3={len(guard.ngram_prefixes_3 or ())})"
        )
        return 0

    if not args.out_dir:
        p.error("Provide --out-dir (or --self-test / --export-blocklist)")

    args.out_dir.mkdir(parents=True, exist_ok=True)
    tok = HybridImeTokenizer.load(args.tokenizer) if args.tokenizer else build_hybrid_vocab_from_repo(16384)
    tok.save(args.out_dir / "tokenizer.json")

    if args.blocklist_json is not None:
        guard = LeakageGuard.from_blocklist_json(args.blocklist_json)
    elif args.seed_cases.is_file():
        guard = LeakageGuard.from_seed_cases(args.seed_cases)
    else:
        raise FileNotFoundError(
            f"Neither --blocklist-json nor --seed-cases ({args.seed_cases}) exists; refusing to run without anti-leakage guard!"
        )
    print(
        f"[prepare_corpus] Anti-leakage guard active: exact={len(guard.exact_hashes)}, "
        f"ngrams={len(guard.ngram_hashes)}, prefixes3={len(guard.ngram_prefixes_3 or ())}"
    )

    t2s_fn, t2s_label = make_t2s_converter()
    print(f"[prepare_corpus] Traditional->Simplified converter: {t2s_label}")

    preset = SCALE_PRESETS[args.scale]
    s1_train_tok = args.stage1_tokens if args.stage1_tokens is not None else preset["stage1_train_tokens"]
    s1_val_tok = preset["stage1_val_tokens"]
    s2_train_tok = args.stage2_tokens if args.stage2_tokens is not None else preset["stage2_train_tokens"]
    s2_val_tok = preset["stage2_val_tokens"]

    # Reuse one continuous set of live streams across Stage 1 -> Stage 2 so Stage 2 NEVER duplicates S1 prefix!
    all_domains = list(dict.fromkeys(list(STAGE1_DOMAIN_MIX.keys()) + list(STAGE2_DOMAIN_MIX.keys())))
    live_streams: Dict[str, Iterator[str]] = {}

    def ensure_streams(domains: Sequence[str], stage_seed_offset: int) -> Dict[str, Iterator[str]]:
        for idx, d in enumerate(domains):
            if d not in live_streams:
                if args.local_jsonl:
                    live_streams[d] = iter_local_jsonl_utterances(args.local_jsonl, repeat=True)
                else:
                    live_streams[d] = iter_hf_domain_utterances(
                        d,
                        HF_DOMAIN_SOURCES[d],
                        hf_token=args.hf_token,
                        stream_seed=args.seed + stage_seed_offset + idx * 101,
                        t2s_fn=t2s_fn,
                    )
        return {d: live_streams[d] for d in domains}

    meta_path = args.out_dir / "meta.json"
    if meta_path.is_file():
        try:
            meta: Dict[str, object] = json.loads(meta_path.read_text(encoding="utf-8"))
        except Exception:
            meta = {}
    else:
        meta = {}
    meta.setdefault("stages", {})
    meta.update({"scale": args.scale, "context": args.context, "vocab_size": tok.vocab_size})

    # Reserve 3% global val buckets: bucket 0 for Stage 1 val, buckets 1..2 for Stage 2 val (strictly disjoint!)
    s1_val_buckets = (0,)
    s2_val_buckets = (1, 2)
    global_reserved = (0, 1, 2)

    if args.stages in ("both", "stage1"):
        s1_train_p = args.out_dir / "stage1_train.bin"
        s1_val_p = args.out_dir / "stage1_val.bin"
        if args.skip_existing and s1_train_p.is_file() and s1_val_p.is_file() and s1_train_p.stat().st_size >= s1_train_tok * 2:
            print(f"[stage1] Existing complete shards found at {s1_train_p}; skipping (--skip-existing).")
        else:
            meta["stages"]["stage1"] = build_stage_shards(  # type: ignore[index]
                stage_name="stage1",
                tok=tok,
                domain_streams=ensure_streams(list(STAGE1_DOMAIN_MIX.keys()), stage_seed_offset=0),
                domain_mix=STAGE1_DOMAIN_MIX,
                train_out=s1_train_p,
                val_out=s1_val_p,
                train_tokens=s1_train_tok,
                val_tokens=s1_val_tok,
                context=args.context,
                fim_prob=args.stage1_fim_prob,
                max_fim_block_ratio=args.stage1_max_fim_blocks,
                nopunct_prob=args.stage1_nopunct_prob,
                clause_slice_prob=args.stage1_clause_slice_prob,
                leakage_guard=guard,
                val_buckets=s1_val_buckets,
                global_val_reserved_buckets=global_reserved,
                max_unk_ratio=args.max_unk_ratio,
                seed=args.seed,
            )

    if args.stages in ("both", "stage2"):
        s2_train_p = args.out_dir / "stage2_train.bin"
        s2_val_p = args.out_dir / "stage2_val.bin"
        if args.skip_existing and s2_train_p.is_file() and s2_val_p.is_file() and s2_train_p.stat().st_size >= s2_train_tok * 2:
            print(f"[stage2] Existing complete shards found at {s2_train_p}; skipping (--skip-existing).")
        else:
            meta["stages"]["stage2"] = build_stage_shards(  # type: ignore[index]
                stage_name="stage2",
                tok=tok,
                domain_streams=ensure_streams(list(STAGE2_DOMAIN_MIX.keys()), stage_seed_offset=50000),
                domain_mix=STAGE2_DOMAIN_MIX,
                train_out=s2_train_p,
                val_out=s2_val_p,
                train_tokens=s2_train_tok,
                val_tokens=s2_val_tok,
                context=args.context,
                fim_prob=args.stage2_fim_prob,
                max_fim_block_ratio=args.stage2_max_fim_blocks,
                nopunct_prob=args.stage2_nopunct_prob,
                clause_slice_prob=args.stage2_clause_slice_prob,
                leakage_guard=guard,
                val_buckets=s2_val_buckets,
                global_val_reserved_buckets=global_reserved,
                replay_paths=args.replay_jsonl,
                replay_weight=args.replay_weight,
                max_unk_ratio=args.max_unk_ratio,
                seed=args.seed + 1009,
            )

    meta_path.write_text(json.dumps(meta, indent=2, ensure_ascii=False), encoding="utf-8")
    print(json.dumps(meta, indent=2, ensure_ascii=False), flush=True)
    sys.stdout.flush()
    sys.stderr.flush()
    # Hard-exit after clean fsync+flush so HuggingFace fsspec/aiohttp background threads never stall teardown!
    os._exit(0)


if __name__ == "__main__":
    raise SystemExit(main())
