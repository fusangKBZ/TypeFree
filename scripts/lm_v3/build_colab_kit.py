#!/usr/bin/env python3
"""Build a tiny (~250 KB) self-contained Google Colab Kit ZIP for TypeNeo-LM v3 training.

Packs everything Colab needs to run `colab_train_typeneo_v3.ipynb` straight from Google Drive
without requiring a `git push` or bundling large dictionary assets:
  - `lm_v3/*.py` (`__init__.py`, `model.py`, `tokenizer.py`, `prepare_corpus.py`,
    `distill_train.py`, `export_v3_safetensors.py`)
  - `tokenizer_16k.json` (deterministically built from TypeNeo's repo dictionaries)
  - `eval_leakage_blocklist.json` (sanitized SHA-256 hashes of frozen 245-case `seed_cases.jsonl`)
  - `README_COLAB.txt`

Usage:
  python -B scripts/lm_v3/build_colab_kit.py --self-test
  python -B scripts/lm_v3/build_colab_kit.py --output ../typeneo_lm_v3_colab_kit.zip
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import sys
import tempfile
from typing import Dict, Optional, Sequence
import zipfile

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from lm_v3.prepare_corpus import DEFAULT_SEED_CASES, LeakageGuard
    from lm_v3.tokenizer import DEFAULT_ASSETS, build_hybrid_vocab_from_repo
else:
    from .prepare_corpus import DEFAULT_SEED_CASES, LeakageGuard
    from .tokenizer import DEFAULT_ASSETS, build_hybrid_vocab_from_repo

LM_V3_DIR = Path(__file__).resolve().parent
KIT_PYTHON_FILES = (
    "__init__.py",
    "model.py",
    "tokenizer.py",
    "prepare_corpus.py",
    "distill_train.py",
    "export_v3_safetensors.py",
)

README_TEXT = """TypeNeo-LM v3 — Google AI Pro Colab Training Kit
================================================

Quick Start:
1. Upload this file (`typeneo_lm_v3_colab_kit.zip`) to Google Drive at:
     MyDrive/TypeNeo_LM_v3/typeneo_lm_v3_colab_kit.zip
2. Upload & open `colab_train_typeneo_v3.ipynb` in Google Colab:
     https://colab.research.google.com/
3. In Colab menu: Runtime -> Change runtime type:
     - Hardware accelerator: L4 GPU (recommended, ~2 CU/hr; A100 also supported)
     - Runtime shape: High-RAM
4. Configure Cell 3 (`pilot_300m` / `standard_1.5b` / `full_3b`) and Run All!
5. When finished, download `typeneo_v3_small_i8.safetensors` (~30 MiB) and
   `typeneo_v3_small_q4.safetensors` (~18.6 MiB) from:
     MyDrive/TypeNeo_LM_v3/exports/<RUN_NAME>/
"""


def build_colab_kit(
    output_zip: Path,
    vocab_size: int = 16384,
    assets_root: Path = DEFAULT_ASSETS,
    seed_cases: Path = DEFAULT_SEED_CASES,
) -> Dict[str, object]:
    tok = build_hybrid_vocab_from_repo(vocab_size, assets_root=assets_root)
    guard = LeakageGuard.from_seed_cases(seed_cases)

    output_zip.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="typeneo_colab_kit_") as td:
        tmp = Path(td)
        tok_path = tmp / "tokenizer_16k.json"
        blk_path = tmp / "eval_leakage_blocklist.json"
        tok.save(tok_path)
        guard.save_blocklist_json(blk_path)

        with zipfile.ZipFile(output_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
            for fname in KIT_PYTHON_FILES:
                src = LM_V3_DIR / fname
                if not src.is_file():
                    raise FileNotFoundError(f"Missing required lm_v3 module: {src}")
                zf.write(src, arcname=f"lm_v3/{fname}")
            zf.write(tok_path, arcname="tokenizer_16k.json")
            zf.write(blk_path, arcname="eval_leakage_blocklist.json")
            zf.writestr("README_COLAB.txt", README_TEXT)

    return {
        "output": str(output_zip),
        "size_bytes": output_zip.stat().st_size,
        "vocab_size": tok.vocab_size,
        "blocklist_exact": len(guard.exact_hashes),
        "blocklist_ngrams": len(guard.ngram_hashes),
        "files": [f"lm_v3/{f}" for f in KIT_PYTHON_FILES] + [
            "tokenizer_16k.json",
            "eval_leakage_blocklist.json",
            "README_COLAB.txt",
        ],
    }


def run_self_test() -> None:
    print("[self-test] Running build_colab_kit.py self-test...")
    with tempfile.TemporaryDirectory(prefix="typeneo_kit_test_") as td:
        zpath = Path(td) / "typeneo_lm_v3_colab_kit.zip"
        info = build_colab_kit(zpath)
        assert zpath.is_file() and info["size_bytes"] > 10_000
        assert info["vocab_size"] == 16384, f"Unexpected vocab size: {info['vocab_size']}"
        assert info["blocklist_exact"] > 100, f"Unexpected blocklist count: {info['blocklist_exact']}"
        with zipfile.ZipFile(zpath, "r") as zf:
            names = set(zf.namelist())
            for req in ("lm_v3/model.py", "lm_v3/prepare_corpus.py", "lm_v3/distill_train.py",
                        "tokenizer_16k.json", "eval_leakage_blocklist.json"):
                assert req in names, f"Missing {req} in kit zip!"
            tok_data = json.loads(zf.read("tokenizer_16k.json").decode("utf-8"))
            assert tok_data["vocab_size"] == 16384
        print(
            f"  [PASS] Built kit zip ({info['size_bytes']:,} bytes, vocab={info['vocab_size']}, "
            f"blocklist={info['blocklist_exact']}/{info['blocklist_ngrams']})"
        )
    print("[self-test] build_colab_kit.py SELF-TEST PASSED!")


def main(argv: Optional[Sequence[str]] = None) -> int:
    p = argparse.ArgumentParser(description="Build standalone Google Colab training kit ZIP for TypeNeo-LM v3")
    p.add_argument("--self-test", action="store_true")
    p.add_argument("--output", "-o", type=Path, default=None)
    p.add_argument("--vocab-size", type=int, default=16384)
    args = p.parse_args(argv)

    if args.self_test:
        run_self_test()
        return 0

    if not args.output:
        p.error("Provide --output <path.zip> (or --self-test)")

    info = build_colab_kit(args.output, vocab_size=args.vocab_size)
    print(json.dumps(info, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
