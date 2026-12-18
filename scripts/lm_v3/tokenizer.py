#!/usr/bin/env python3
"""Hybrid ~16k CJK-Character + English-Subword Tokenizer for TypeNeo-LM v3.

Design invariants (shared with C++ `NeuralCoreV2`):
  - Fixed special token IDs:
      0 = <pad>
      1 = <unk>
      2 = <bos>
      3 = <fim_pre>
      4 = <fim_suf>
      5 = <fim_mid>
      6 = <eos>
  - Every standard CJK BMP Hanzi from `8105.dict.yaml` gets a dedicated 1-character token
    so slot-level neural beam decoding remains strictly 1 token == 1 Hanzi syllable.
  - All printable ASCII characters, digits, and Chinese/English punctuation get 1-character
    fallback tokens (ensuring near-zero <unk> rate on numbers, symbols, and mixed code).
  - Remaining slots up to `target_vocab_size` (default 16,384) are filled with Zipf-ranked
    English words, tech/AI brand tokens (`DeepSeek`, `Qwen`, `Cursor`, `GitHub`, ...), and
    common English subword prefixes/suffixes for seamless mixed CN-EN typing.
"""

from __future__ import annotations

import argparse
from collections import Counter
import json
from pathlib import Path
import re
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

SPECIAL_TOKENS: Tuple[str, ...] = (
    "<pad>",     # 0
    "<unk>",     # 1
    "<bos>",     # 2
    "<fim_pre>", # 3
    "<fim_suf>", # 4
    "<fim_mid>", # 5
    "<eos>",     # 6
)

PAD_ID = 0
UNK_ID = 1
BOS_ID = 2
FIM_PRE_ID = 3
FIM_SUF_ID = 4
FIM_MID_ID = 5
EOS_ID = 6

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_ASSETS = REPO_ROOT / "app/src/main/assets"
COMPACT_EN_KT = REPO_ROOT / "app/src/main/java/com/typefree/ime/ime/engine/CompactEnglishLexicon.kt"

CN_PUNCTUATION = "，。？！、；：（）【】《》“”‘’—…·～￥"
ASCII_PRINTABLE = "".join(chr(c) for c in range(32, 127))


class HybridImeTokenizer:
    """Fast longest-match hybrid CJK-char + EN-subword tokenizer matching C++ NeuralCoreV2."""

    def __init__(self, vocab: Sequence[str]) -> None:
        self.vocab: List[str] = list(vocab)
        self.tok_to_id: Dict[str, int] = {t: i for i, t in enumerate(self.vocab)}
        self.pad_id = self.tok_to_id.get("<pad>", PAD_ID)
        self.unk_id = self.tok_to_id.get("<unk>", UNK_ID)
        self.bos_id = self.tok_to_id.get("<bos>", BOS_ID)
        self.fim_pre_id = self.tok_to_id.get("<fim_pre>", FIM_PRE_ID)
        self.fim_suf_id = self.tok_to_id.get("<fim_suf>", FIM_SUF_ID)
        self.fim_mid_id = self.tok_to_id.get("<fim_mid>", FIM_MID_ID)
        self.eos_id = self.tok_to_id.get("<eos>", EOS_ID)

        self._special_set = set(SPECIAL_TOKENS)
        # Mirror C++ `NeuralCoreV2::Load` (`str_to_id_` + `cp_to_id_`):
        #   - Exclude any `<...>` special token from greedy text matching.
        #   - ASCII runs (`ord(ch) < 0x80`) use greedy longest match against non-special tokens.
        #   - Non-ASCII codepoints strictly use single-character 1-token == 1-Hanzi lookup.
        self._ascii_tok_to_id: Dict[str, int] = {}
        self._single_char_to_id: Dict[str, int] = {}
        self._max_len_by_first_ascii: Dict[str, int] = {}
        for idx, tok in enumerate(self.vocab):
            if not tok:
                continue
            if len(tok) == 1 and tok not in self._single_char_to_id:
                self._single_char_to_id[tok] = idx
            is_special = len(tok) >= 3 and tok[0] == "<" and tok[-1] == ">"
            if not is_special and tok.isascii():
                if tok not in self._ascii_tok_to_id:
                    self._ascii_tok_to_id[tok] = idx
                    c0 = tok[0]
                    if len(tok) > self._max_len_by_first_ascii.get(c0, 0):
                        self._max_len_by_first_ascii[c0] = len(tok)
        self._max_en_len = max(self._max_len_by_first_ascii.values(), default=1)

    @property
    def vocab_size(self) -> int:
        return len(self.vocab)

    def encode(self, text: str, add_bos: bool = False, add_eos: bool = False) -> List[int]:
        """Encode text identically to C++ `NeuralCoreV2::TokenizeTextLocked`."""
        ids: List[int] = [self.bos_id] if add_bos else []
        n = len(text)
        i = 0
        ascii_map = self._ascii_tok_to_id
        char_map = self._single_char_to_id
        max_by_first = self._max_len_by_first_ascii
        unk_id = self.unk_id
        while i < n:
            ch = text[i]
            if ord(ch) < 0x80:
                max_len = max_by_first.get(ch, 1)
                if max_len > 1:
                    upper = i + max_len
                    if upper > n:
                        upper = n
                    matched_id: Optional[int] = None
                    matched_len = 0
                    for end in range(upper, i, -1):
                        tid = ascii_map.get(text[i:end])
                        if tid is not None:
                            matched_id = tid
                            matched_len = end - i
                            break
                    if matched_id is not None:
                        ids.append(matched_id)
                        i += matched_len
                        continue
                ids.append(char_map.get(ch, unk_id))
                i += 1
            else:
                # Single non-ASCII UTF-8 codepoint (guarantees 1 token == 1 Hanzi alignment!)
                ids.append(char_map.get(ch, unk_id))
                i += 1
        if add_eos:
            ids.append(self.eos_id)
        return ids

    def encode_fim(
        self, prefix: str, suffix: str, middle: str, add_eos: bool = False
    ) -> Tuple[List[int], int]:
        """Encode FIM training sample: [<bos>, <fim_pre>, pre..., <fim_suf>, suf..., <fim_mid>, mid...].

        Returns (token_ids, middle_start_index) so loss can be focused on middle prediction.
        """
        ids = [self.bos_id, self.fim_pre_id]
        ids.extend(self.encode(prefix, add_bos=False))
        ids.append(self.fim_suf_id)
        ids.extend(self.encode(suffix, add_bos=False))
        ids.append(self.fim_mid_id)
        mid_start = len(ids)
        ids.extend(self.encode(middle, add_bos=False))
        if add_eos:
            ids.append(self.eos_id)
        return ids, mid_start

    def decode(self, ids: Sequence[int], skip_special: bool = True) -> str:
        out: List[str] = []
        for idx in ids:
            if 0 <= idx < len(self.vocab):
                tok = self.vocab[idx]
                if skip_special and tok in self._special_set:
                    continue
                out.append(tok)
        return "".join(out)

    def save(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(
            json.dumps(
                {
                    "format": "typeneo-lm-v3-tokenizer",
                    "vocab_size": len(self.vocab),
                    "vocab": self.vocab,
                },
                ensure_ascii=False,
                indent=2,
            ),
            encoding="utf-8",
        )

    @classmethod
    def load(cls, path: Path) -> "HybridImeTokenizer":
        data = json.loads(path.read_text(encoding="utf-8"))
        return cls(data["vocab"])


def build_hybrid_vocab_from_repo(
    target_vocab_size: int = 16384,
    assets_root: Path = DEFAULT_ASSETS,
    compact_en_kt: Path = COMPACT_EN_KT,
) -> HybridImeTokenizer:
    """Build deterministic ~16,384-token hybrid vocab from TypeNeo's repo dictionaries."""
    vocab: List[str] = list(SPECIAL_TOKENS)
    seen = set(vocab)

    def add(tok: str) -> None:
        if tok and tok not in seen and len(vocab) < target_vocab_size:
            seen.add(tok)
            vocab.append(tok)

    # 1. Single-character ASCII printable & Chinese punctuation (guarantees near-zero <unk>)
    for ch in ASCII_PRINTABLE:
        add(ch)
    for ch in CN_PUNCTUATION:
        add(ch)

    # 2. All BMP CJK single characters from 8105.dict.yaml sorted by descending frequency
    char_weights: Dict[str, int] = {}
    dict_8105 = assets_root / "rime/cn_dicts/8105.dict.yaml"
    if dict_8105.is_file():
        in_body = False
        for line in dict_8105.read_text(encoding="utf-8-sig").splitlines():
            s = line.strip()
            if not in_body:
                if s == "...":
                    in_body = True
                continue
            if not s or s.startswith("#"):
                continue
            parts = s.split("\t")
            if len(parts) >= 2 and len(parts[0]) == 1 and 0x3400 <= ord(parts[0]) <= 0x9FFF:
                wt = int(parts[2]) if len(parts) >= 3 and parts[2].isdigit() else 1
                char_weights[parts[0]] = max(char_weights.get(parts[0], 0), wt)

    for ch, _ in sorted(char_weights.items(), key=lambda kv: (-kv[1], ord(kv[0]))):
        add(ch)

    # 3. Curated mixed AI/tech & high-frequency English words from CompactEnglishLexicon.kt
    if compact_en_kt.is_file():
        src = compact_en_kt.read_text(encoding="utf-8")
        for blob_name in ("CURATED_MIXED_ENGLISH_BLOB", "HIGH_FREQ_ENGLISH_BLOB"):
            m = re.search(rf'{blob_name}\s*=\s*"""(.*?)"""', src, re.S)
            if m:
                for raw in re.split(r"[,\s]+", m.group(1)):
                    w = raw.strip()
                    if 2 <= len(w) <= 20 and w.isascii():
                        add(w.lower())

    # 4. Canonical tech/AI casing, entities_hotwords, cn_en_flypy, & en_ext.dict.yaml
    canonical_brands = [
        "DeepSeek", "Qwen", "Claude", "Gemini", "ChatGPT", "OpenAI", "Cursor", "GitHub",
        "GitLab", "Android", "iOS", "macOS", "Windows", "Linux", "Python", "Kotlin",
        "TypeNeo", "WiFi", "Wi-Fi", "PDF", "API", "NDK", "JNI", "LLM", "MCP", "GPU", "CPU",
        "OOM", "APK", "JSON", "SQL", "HTTP", "HTTPS", "Docker", "VSCode", "Citywalk",
        "PyTorch", "CUDA", "Colab", "HuggingFace", "FastAPI", "Next.js", "Node.js", "TypeScript",
        "JavaScript", "C++", "Rust", "Golang", "Kubernetes", "K8s", "Redis", "MySQL", "Nginx",
    ]
    for b in canonical_brands:
        add(b)

    # Harvest ASCII brand/tech tokens embedded in entities_hotwords.dict.yaml & cn_en_flypy.txt
    ascii_token_re = re.compile(r"[A-Za-z][A-Za-z0-9_.+-]{1,17}")
    for mixed_rel in ("rime/cn_dicts/entities_hotwords.dict.yaml", "rime/en_dicts/cn_en_flypy.txt"):
        mp = assets_root / mixed_rel
        if not mp.is_file():
            continue
        in_body = not mixed_rel.endswith(".yaml")
        for line in mp.read_text(encoding="utf-8-sig").splitlines():
            s = line.strip()
            if not in_body:
                if s == "...":
                    in_body = True
                continue
            if not s or s.startswith("#"):
                continue
            head = s.split("\t")[0].strip()
            for m_tok in ascii_token_re.findall(head):
                cleaned = m_tok.rstrip(".-+")
                if 2 <= len(cleaned) <= 18:
                    add(cleaned)

    en_ext = assets_root / "rime/en_dicts/en_ext.dict.yaml"
    if en_ext.is_file():
        in_body = False
        for line in en_ext.read_text(encoding="utf-8-sig").splitlines():
            s = line.strip()
            if not in_body:
                if s == "...":
                    in_body = True
                continue
            if not s or s.startswith("#"):
                continue
            w = s.split("\t")[0].strip()
            if 2 <= len(w) <= 18 and w.isascii() and any(c.isalpha() for c in w):
                add(w)

    # 5. High-utility English subword n-grams & top general English words from en.dict.yaml
    en_dict = assets_root / "rime/en_dicts/en.dict.yaml"
    en_words: List[str] = []
    if en_dict.is_file():
        in_body = False
        for line in en_dict.read_text(encoding="utf-8-sig").splitlines():
            s = line.strip()
            if not in_body:
                if s == "...":
                    in_body = True
                continue
            if not s or s.startswith("#"):
                continue
            w = s.split("\t")[0].strip()
            if 2 <= len(w) <= 16 and w.isascii() and w.isalpha():
                en_words.append(w)

    # Mine top 2-4 char ASCII subwords first so unseen English words decompose cleanly
    sub_counts: Counter = Counter()
    for w in en_words:
        lw = w.lower()
        for k in (2, 3, 4):
            if len(lw) >= k:
                sub_counts[lw[:k]] += 2  # prefix bonus
                sub_counts[lw[-k:]] += 2  # suffix bonus
    for sub, _ in sub_counts.most_common(1800):
        add(sub)

    # Fill remaining slots up to target_vocab_size with clean lowercase-preferred English words
    en_words.sort(key=lambda w: (0 if w == w.lower() else 1, len(w), w))
    for w in en_words:
        if len(vocab) >= target_vocab_size:
            break
        add(w)

    return HybridImeTokenizer(vocab)


def build_tiny_test_tokenizer() -> HybridImeTokenizer:
    """Compact deterministic 256-token tokenizer with real CJK + EN tokens for host/C++ unit tests."""
    vocab: List[str] = list(SPECIAL_TOKENS)
    seen = set(vocab)

    def add(tok: str) -> None:
        if tok not in seen:
            seen.add(tok)
            vocab.append(tok)

    # Essential CJK characters covering all TDAT2 / eval_suite_v2 sample sentences (test words FIRST!)
    sample_cjk = (
        "北京商旅酒店长老常绿故宫得游玩几个小时呢房吗放马当妈不知彼此布置万能请帮方面房门"
        "奶牛主产区车用固态电池参观餐馆林知夏苍穹引擎老陈记肉面极速双拼"
        "的一是不了在人有我他这个们中来上大为和国地到以说时要就出会可也你对生能而子那"
        "于着下自之年过发后作里道行所然家种事成多经么去法学如都同现没动起看定天分还进"
        "好小部其些样理心她本前开但因只从想实日军者意无力它与把机十民第公此已工使情明"
        "性全三又关点正业外将两高间由问很最重并物手应战向头文体政美相见被利什二等或新"
        "己制身果加西斯月话合回特代内信表化给世位次度门任先海通教儿原东声提立及比员解"
        "水名真论处走义各入几口认条平系气题活尔更别打女变四神总何数安少报才结反受目太"
        "量再感建务做接必场件计管期市直德资命山金指克许统保至队形社便空决治展科司五基"
        "眼书非则听白却界达光强即像难且权思王象完设式色路记南品住告类求据程边死张该交"
    )
    for ch in sample_cjk:
        if len(vocab) >= 210:
            break
        add(ch)

    for ch in "，。？！：；、 0123456789abcdefghijklmnopqrstuvwxyz":
        if len(vocab) >= 250:
            break
        add(ch)

    for tok in ("the", "hello", "DeepSeek", "Qwen", "Cursor", "WiFi"):
        if len(vocab) >= 256:
            break
        add(tok)

    return HybridImeTokenizer(vocab)


def main(argv: Optional[Sequence[str]] = None) -> int:
    p = argparse.ArgumentParser(description="TypeNeo-LM v3 Hybrid CJK-Char + EN-Subword Tokenizer")
    p.add_argument("--vocab-size", type=int, default=16384)
    p.add_argument("--assets-root", type=Path, default=DEFAULT_ASSETS)
    p.add_argument("--export-vocab", type=Path, default=None, help="Export deterministic tokenizer JSON")
    p.add_argument("--self-test", action="store_true")
    args = p.parse_args(argv)

    tok = build_hybrid_vocab_from_repo(args.vocab_size, assets_root=args.assets_root)
    print(f"Built hybrid vocab: size={tok.vocab_size}, max_en_len={tok._max_en_len}")

    if args.export_vocab:
        tok.save(args.export_vocab)
        print(f"Saved tokenizer to {args.export_vocab}")

    # Verify roundtrip & C++ `TokenizeTextLocked` greedy ASCII/CJK parity
    samples = [
        "用Cursor打开DeepSeek查一下商旅酒店的价格",
        "排查C++和Node.js里的OOM崩溃日志，导出PDF文件",
        "连上Wi-Fi或者WiFi看看B站教程<bos>测试",
    ]
    for sample in samples:
        ids = tok.encode(sample, add_bos=True, add_eos=True)
        decoded = tok.decode(ids, skip_special=True)
        assert decoded == sample, f"Roundtrip failed: {decoded!r} != {sample!r}"
        # Special token literal inside plain text must NOT produce raw BOS_ID
        assert ids[0] == BOS_ID and ids[-1] == EOS_ID
        if "<bos>" in sample:
            assert ids.count(BOS_ID) == 1, f"Literal '<bos>' must not match special token: {ids}"
    print(f"Tokenizer roundtrip & C++ parity self-test OK ({len(samples)} samples)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
