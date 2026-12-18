#!/usr/bin/env python3
"""Export & Verify `typeneo-lm-v3` Quantized Safetensors (`I8` per-row & `Q4_0` group-32).

Exact pinned contract (shared with `ime-core-native` C++ `NeuralCoreV2`):
  - `__metadata__`:
      format       = "typeneo-lm-v3"
      vocab        = JSON string array
      n_layer, n_embd, n_head, n_kv_head, ffn_dim, context, rope_theta, sink_tokens,
      rms_norm_eps, quant_type ("I8" | "Q4_0"), fim_pre_id, fim_suf_id, fim_mid_id,
      bos_id, unk_id
  - Tensors:
      tok.weight (+ tok.weight.scale)
      blocks.{i}.rms1.weight (F32)
      blocks.{i}.wq.weight (+ .scale)
      blocks.{i}.wk.weight (+ .scale)
      blocks.{i}.wv.weight (+ .scale)
      blocks.{i}.wo.weight (+ .scale)
      blocks.{i}.rms2.weight (F32)
      blocks.{i}.w_gate.weight (+ .scale)
      blocks.{i}.w_up.weight (+ .scale)
      blocks.{i}.w_down.weight (+ .scale)
      rms_f.weight (F32)
      aux_next2.weight (+ .scale) [optional]

Quantization encodings:
  - `I8` (per-row symmetric):
      scale[r]  = max(|W[r, :]|) / 127.0  (F32, shape [rows])
      q[r, c]   = clamp(round(W[r, c] / scale[r]), -127, 127)  (I8, shape [rows, cols])
      dequant   = float(q[r, c]) * scale[r]
  - `Q4_0` (group-32 symmetric, cols % 32 == 0):
      scale[r, g] = max(|W[r, 32g : 32g+32]|) / 7.0  (F32, shape [rows, cols // 32])
      q[r, c]     = clamp(round(W[r, c] / scale[r, c // 32]), -8, 7)
      packed[r, j] = ((q[r, 2j] + 8) & 0x0F) | (((q[r, 2j+1] + 8) & 0x0F) << 4)  (U8, shape [rows, cols // 2])
      dequant     = (float(nibble) - 8.0) * scale[r, c // 32]

Usage:
  python -B scripts/lm_v3/export_v3_safetensors.py --self-test
  python -B scripts/lm_v3/export_v3_safetensors.py --ckpt runs/v3/typeneo_v3_ckpt.pt --quant I8 --output out.safetensors
"""

from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import shutil
import struct
import sys
import tempfile
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np
import torch
import torch.nn.functional as F

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from lm_v3.model import PRESET_CONFIGS, TypeNeoLMv3, TypeNeoV3Config
    from lm_v3.tokenizer import HybridImeTokenizer, build_tiny_test_tokenizer
else:
    from .model import PRESET_CONFIGS, TypeNeoLMv3, TypeNeoV3Config
    from .tokenizer import HybridImeTokenizer, build_tiny_test_tokenizer

DEFAULT_SCRATCH_TINY_I8 = Path(tempfile.gettempdir()) / "typeneo_test_tiny_v3.safetensors"
DEFAULT_SCRATCH_TINY_Q4 = Path(tempfile.gettempdir()) / "typeneo_test_tiny_v3_q4.safetensors"

REQUIRED_METADATA_KEYS: Tuple[str, ...] = (
    "format",
    "vocab",
    "n_layer",
    "n_embd",
    "n_head",
    "n_kv_head",
    "ffn_dim",
    "context",
    "rope_theta",
    "sink_tokens",
    "rms_norm_eps",
    "quant_type",
    "fim_pre_id",
    "fim_suf_id",
    "fim_mid_id",
    "bos_id",
    "unk_id",
)

DTYPE_TO_NP: Dict[str, np.dtype] = {
    "F32": np.dtype("<f4"),
    "I8": np.dtype("i1"),
    "U8": np.dtype("u1"),
}

NP_TO_DTYPE: Dict[np.dtype, str] = {v: k for k, v in DTYPE_TO_NP.items()}


# ---------------------------------------------------------------------------
# Quantizers & Dequantizers
# ---------------------------------------------------------------------------

def quantize_i8_per_row(w: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
    """Per-row symmetric I8 quantization. Returns (q_i8 [rows, cols], scale_f32 [rows])."""
    wf = np.asarray(w, dtype=np.float32)
    assert wf.ndim == 2
    max_abs = np.max(np.abs(wf), axis=1)
    scale = np.where(max_abs > 0.0, max_abs / 127.0, 1.0).astype("<f4")
    q = np.clip(np.rint(wf / scale[:, None]), -127.0, 127.0).astype(np.int8)
    return q, scale


def dequantize_i8_per_row(q: np.ndarray, scale: np.ndarray) -> np.ndarray:
    return q.astype(np.float32) * scale.astype(np.float32)[:, None]


def quantize_q4_0_group32(w: np.ndarray) -> Tuple[np.ndarray, np.ndarray]:
    """Group-32 symmetric Q4_0 quantization.

    Returns:
      - packed_u8: [rows, cols // 2] uint8 (low nibble = even col + 8, high nibble = odd col + 8)
      - scale_f32: [rows, cols // 32] float32
    """
    wf = np.asarray(w, dtype=np.float32)
    assert wf.ndim == 2 and wf.shape[1] % 32 == 0, f"Q4_0 requires cols % 32 == 0, got {wf.shape}"
    rows, cols = wf.shape
    groups = cols // 32
    wg = wf.reshape(rows, groups, 32)
    max_abs = np.max(np.abs(wg), axis=2)
    scale = np.where(max_abs > 0.0, max_abs / 7.0, 1.0).astype("<f4")
    q = np.clip(np.rint(wg / scale[:, :, None]), -8.0, 7.0).astype(np.int8).reshape(rows, cols)
    u = (q.astype(np.int16) + 8).astype(np.uint8)  # [0..15]
    lo = u[:, 0::2] & 0x0F
    hi = (u[:, 1::2] & 0x0F) << 4
    packed = (lo | hi).astype(np.uint8)
    return packed, scale


def dequantize_q4_0_group32(packed: np.ndarray, scale: np.ndarray) -> np.ndarray:
    rows, half_cols = packed.shape
    cols = half_cols * 2
    assert cols % 32 == 0 and scale.shape == (rows, cols // 32)
    lo = (packed & 0x0F).astype(np.int16) - 8
    hi = ((packed >> 4) & 0x0F).astype(np.int16) - 8
    q = np.empty((rows, cols), dtype=np.float32)
    q[:, 0::2] = lo.astype(np.float32)
    q[:, 1::2] = hi.astype(np.float32)
    return (q.reshape(rows, cols // 32, 32) * scale.astype(np.float32)[:, :, None]).reshape(rows, cols)


# ---------------------------------------------------------------------------
# Pure Binary Safetensors Writer & Reader (100% spec compliant, 8-byte aligned)
# ---------------------------------------------------------------------------

def write_safetensors(path: Path, tensors: Dict[str, np.ndarray], metadata: Dict[str, str]) -> int:
    """Write standard HuggingFace safetensors file with deterministic sorted tensor order."""
    header: Dict[str, object] = {"__metadata__": {k: str(v) for k, v in metadata.items()}}
    blobs: List[bytes] = []
    offset = 0

    for name in sorted(tensors.keys()):
        arr = np.ascontiguousarray(tensors[name])
        dt_str = NP_TO_DTYPE.get(arr.dtype)
        if dt_str is None:
            if arr.dtype == np.float32:
                arr = arr.astype("<f4")
                dt_str = "F32"
            else:
                raise ValueError(f"Unsupported dtype for {name}: {arr.dtype}")
        raw = arr.tobytes()
        end = offset + len(raw)
        header[name] = {
            "dtype": dt_str,
            "shape": list(arr.shape),
            "data_offsets": [offset, end],
        }
        blobs.append(raw)
        offset = end

    hdr_bytes = json.dumps(header, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    # Pad header JSON with trailing spaces so data payload starts on an 8-byte boundary
    pad = (8 - (len(hdr_bytes) & 7)) & 7
    if pad:
        hdr_bytes += b" " * pad

    path.parent.mkdir(parents=True, exist_ok=True)
    # Atomic crash-safe write (stage locally first, then copy to .tmp + fsync + os.replace for Drive FUSE safety)
    tmp_dst = path.with_suffix(path.suffix + ".tmp")
    with tempfile.NamedTemporaryFile(prefix="typeneo_st_", suffix=".tmp", delete=False) as local_fp:
        local_tmp = Path(local_fp.name)
        local_fp.write(struct.pack("<Q", len(hdr_bytes)))
        local_fp.write(hdr_bytes)
        for b in blobs:
            local_fp.write(b)
        local_fp.flush()
        os.fsync(local_fp.fileno())
    try:
        shutil.copyfile(local_tmp, tmp_dst)
        with tmp_dst.open("rb+") as dfp:
            dfp.flush()
            os.fsync(dfp.fileno())
        os.replace(tmp_dst, path)
    finally:
        if local_tmp.exists():
            local_tmp.unlink()
    return 8 + len(hdr_bytes) + offset


def read_safetensors(path: Path) -> Tuple[Dict[str, str], Dict[str, np.ndarray]]:
    """Read safetensors file and return (metadata, tensor_name -> numpy array)."""
    raw = path.read_bytes()
    if len(raw) < 16:
        raise ValueError("Safetensors file too small")
    hdr_len = struct.unpack_from("<Q", raw, 0)[0]
    hdr_end = 8 + hdr_len
    header = json.loads(raw[8:hdr_end].decode("utf-8"))
    meta = dict(header.pop("__metadata__", {}))
    tensors: Dict[str, np.ndarray] = {}
    for name, info in header.items():
        dt = DTYPE_TO_NP[info["dtype"]]
        start, stop = info["data_offsets"]
        arr = np.frombuffer(raw[hdr_end + start : hdr_end + stop], dtype=dt).copy().reshape(info["shape"])
        tensors[name] = arr
    return meta, tensors


# ---------------------------------------------------------------------------
# High-Level TypeNeo-LM v3 Exporter & Verifier
# ---------------------------------------------------------------------------

def export_model_to_v3_safetensors(
    model: TypeNeoLMv3,
    vocab: Sequence[str],
    output_path: Path,
    quant_type: str = "I8",
) -> Dict[str, object]:
    assert quant_type in ("I8", "Q4_0"), f"Unsupported quant_type: {quant_type}"
    cfg = model.cfg
    assert len(vocab) == cfg.vocab_size, f"vocab len {len(vocab)} != cfg.vocab_size {cfg.vocab_size}"

    tensors: Dict[str, np.ndarray] = {}

    def add_quant_linear(name: str, weight_t: torch.Tensor) -> None:
        arr = weight_t.detach().cpu().float().numpy()
        if quant_type == "I8":
            q, s = quantize_i8_per_row(arr)
        else:
            q, s = quantize_q4_0_group32(arr)
        tensors[name] = q
        tensors[name + ".scale"] = s

    def add_norm(name: str, weight_t: torch.Tensor) -> None:
        tensors[name] = weight_t.detach().cpu().float().numpy().astype("<f4")

    add_quant_linear("tok.weight", model.tok.weight)
    for i, blk in enumerate(model.blocks):
        prefix = f"blocks.{i}."
        add_norm(prefix + "rms1.weight", blk.rms1.weight)
        add_quant_linear(prefix + "wq.weight", blk.wq.weight)
        add_quant_linear(prefix + "wk.weight", blk.wk.weight)
        add_quant_linear(prefix + "wv.weight", blk.wv.weight)
        add_quant_linear(prefix + "wo.weight", blk.wo.weight)
        add_norm(prefix + "rms2.weight", blk.rms2.weight)
        add_quant_linear(prefix + "w_gate.weight", blk.w_gate.weight)
        add_quant_linear(prefix + "w_up.weight", blk.w_up.weight)
        add_quant_linear(prefix + "w_down.weight", blk.w_down.weight)

    add_norm("rms_f.weight", model.rms_f.weight)
    if model.aux_next2 is not None:
        add_quant_linear("aux_next2.weight", model.aux_next2.weight)

    metadata = {
        "format": "typeneo-lm-v3",
        "vocab": json.dumps(list(vocab), ensure_ascii=False, separators=(",", ":")),
        "n_layer": str(cfg.n_layer),
        "n_embd": str(cfg.n_embd),
        "n_head": str(cfg.n_head),
        "n_kv_head": str(cfg.n_kv_head),
        "ffn_dim": str(cfg.ffn_dim),
        "context": str(cfg.context),
        "rope_theta": str(cfg.rope_theta),
        "sink_tokens": str(cfg.sink_tokens),
        "rms_norm_eps": str(cfg.rms_norm_eps),
        "quant_type": quant_type,
        "fim_pre_id": str(cfg.fim_pre_id),
        "fim_suf_id": str(cfg.fim_suf_id),
        "fim_mid_id": str(cfg.fim_mid_id),
        "bos_id": str(cfg.bos_id),
        "unk_id": str(cfg.unk_id),
    }

    n_bytes = write_safetensors(output_path, tensors, metadata)
    return {
        "output": str(output_path),
        "quant_type": quant_type,
        "file_size_bytes": n_bytes,
        "tensor_count": len(tensors),
    }


def load_v3_safetensors_as_model(path: Path) -> Tuple[TypeNeoLMv3, HybridImeTokenizer, Dict[str, str]]:
    """Validate pinned `typeneo-lm-v3` contract and dequantize back into a runnable TypeNeoLMv3."""
    meta, tensors = read_safetensors(path)
    for k in REQUIRED_METADATA_KEYS:
        if k not in meta:
            raise ValueError(f"Missing required __metadata__ key: {k}")
    if meta["format"] != "typeneo-lm-v3":
        raise ValueError(f"Unexpected format: {meta['format']!r}")
    quant_type = meta["quant_type"]
    if quant_type not in ("I8", "Q4_0"):
        raise ValueError(f"Unsupported quant_type: {quant_type!r}")

    vocab = json.loads(meta["vocab"])
    has_aux = "aux_next2.weight" in tensors
    cfg = TypeNeoV3Config(
        vocab_size=len(vocab),
        n_layer=int(meta["n_layer"]),
        n_embd=int(meta["n_embd"]),
        n_head=int(meta["n_head"]),
        n_kv_head=int(meta["n_kv_head"]),
        ffn_dim=int(meta["ffn_dim"]),
        context=int(meta["context"]),
        rope_theta=float(meta["rope_theta"]),
        sink_tokens=int(meta["sink_tokens"]),
        rms_norm_eps=float(meta["rms_norm_eps"]),
        use_aux_next2=has_aux,
        bos_id=int(meta["bos_id"]),
        unk_id=int(meta["unk_id"]),
        fim_pre_id=int(meta["fim_pre_id"]),
        fim_suf_id=int(meta["fim_suf_id"]),
        fim_mid_id=int(meta["fim_mid_id"]),
    )
    model = TypeNeoLMv3(cfg).eval()

    def deq(name: str) -> torch.Tensor:
        q = tensors[name]
        s = tensors[name + ".scale"]
        if quant_type == "I8":
            return torch.from_numpy(dequantize_i8_per_row(q, s))
        return torch.from_numpy(dequantize_q4_0_group32(q, s))

    with torch.no_grad():
        model.tok.weight.copy_(deq("tok.weight"))
        for i, blk in enumerate(model.blocks):
            p = f"blocks.{i}."
            blk.rms1.weight.copy_(torch.from_numpy(tensors[p + "rms1.weight"]))
            blk.wq.weight.copy_(deq(p + "wq.weight"))
            blk.wk.weight.copy_(deq(p + "wk.weight"))
            blk.wv.weight.copy_(deq(p + "wv.weight"))
            blk.wo.weight.copy_(deq(p + "wo.weight"))
            blk.rms2.weight.copy_(torch.from_numpy(tensors[p + "rms2.weight"]))
            blk.w_gate.weight.copy_(deq(p + "w_gate.weight"))
            blk.w_up.weight.copy_(deq(p + "w_up.weight"))
            blk.w_down.weight.copy_(deq(p + "w_down.weight"))
        model.rms_f.weight.copy_(torch.from_numpy(tensors["rms_f.weight"]))
        if model.aux_next2 is not None:
            model.aux_next2.weight.copy_(deq("aux_next2.weight"))

    return model, HybridImeTokenizer(vocab), meta


def run_self_test(
    out_i8: Path = DEFAULT_SCRATCH_TINY_I8,
    out_q4: Path = DEFAULT_SCRATCH_TINY_Q4,
) -> None:
    print("[self-test] Running TypeNeo-LM v3 safetensors export & round-trip parity self-test...")
    torch.manual_seed(20261218)
    tok = build_tiny_test_tokenizer()
    cfg = TypeNeoV3Config(
        vocab_size=tok.vocab_size,
        n_layer=2,
        n_embd=64,
        n_head=4,
        n_kv_head=2,
        ffn_dim=128,
        context=256,
        rope_theta=10000.0,
        sink_tokens=4,
        rms_norm_eps=1e-6,
        use_aux_next2=True,
    )
    model = TypeNeoLMv3(cfg).eval()

    # Deterministic Chinese test sequence for PyTorch <-> C++ parity checking
    sample_text = "北京商旅酒店"
    ids = tok.encode(sample_text, add_bos=True)
    assert tok.unk_id not in ids, f"Unexpected <unk> in sample_text ids: {ids}"
    seq = torch.tensor([ids], dtype=torch.long)
    with torch.no_grad():
        fp32_logits, fp32_aux = model(seq, return_aux_next2=True)
        fp32_lp = F.log_softmax(fp32_logits, dim=-1)

    # 1. Export & verify I8 -> scratch/test_tiny_v3.safetensors
    info_i8 = export_model_to_v3_safetensors(model, tok.vocab, out_i8, quant_type="I8")
    m_i8, tok_i8, meta_i8 = load_v3_safetensors_as_model(out_i8)
    assert tok_i8.vocab == tok.vocab and meta_i8["quant_type"] == "I8"
    with torch.no_grad():
        i8_logits, i8_aux = m_i8(seq, return_aux_next2=True)
        i8_lp = F.log_softmax(i8_logits, dim=-1)
    i8_max_err = (fp32_logits - i8_logits).abs().max().item()
    i8_lp_err = (fp32_lp - i8_lp).abs().max().item()
    i8_aux_err = (fp32_aux - i8_aux).abs().max().item()
    assert i8_max_err < 1.5e-2 and i8_lp_err < 1.5e-2, f"I8 parity exceeded: logit={i8_max_err}, lp={i8_lp_err}"
    # Compute exact conditional sequence mean log-prob for C++ cross-check
    seq_target_lps = [float(i8_lp[0, t, ids[t + 1]].item()) for t in range(len(ids) - 1)]
    mean_seq_lp = sum(seq_target_lps) / len(seq_target_lps)
    print(
        f"  [PASS] I8 export ({info_i8['file_size_bytes']:,} B, {info_i8['tensor_count']} tensors) -> {out_i8}\n"
        f"         max_logit_err={i8_max_err:.5f}, max_logprob_err={i8_lp_err:.5f}, max_aux_err={i8_aux_err:.5f}\n"
        f"         ref '{sample_text}' ids={ids} mean_logprob={mean_seq_lp:.6f}"
    )

    # 2. Export & verify Q4_0 -> scratch/test_tiny_v3_q4.safetensors
    info_q4 = export_model_to_v3_safetensors(model, tok.vocab, out_q4, quant_type="Q4_0")
    m_q4, tok_q4, meta_q4 = load_v3_safetensors_as_model(out_q4)
    assert tok_q4.vocab == tok.vocab and meta_q4["quant_type"] == "Q4_0"
    with torch.no_grad():
        q4_logits, _ = m_q4(seq, return_aux_next2=False)
        q4_lp = F.log_softmax(q4_logits, dim=-1)
    q4_max_err = (fp32_logits - q4_logits).abs().max().item()
    q4_lp_err = (fp32_lp - q4_lp).abs().max().item()
    assert q4_max_err < 0.15 and q4_lp_err < 0.15, f"Q4_0 parity exceeded: logit={q4_max_err}, lp={q4_lp_err}"
    assert info_q4["file_size_bytes"] < info_i8["file_size_bytes"], "Expected Q4_0 smaller than I8"
    print(
        f"  [PASS] Q4_0 export ({info_q4['file_size_bytes']:,} B, {info_q4['tensor_count']} tensors) -> {out_q4}\n"
        f"         max_logit_err={q4_max_err:.5f}, max_logprob_err={q4_lp_err:.5f}"
    )

    # 3. Verify FIM sequence forward on loaded I8 model
    fim_ids, _ = tok_i8.encode_fim("北京", "酒店", "商旅")
    with torch.no_grad():
        fim_logits, _ = m_i8(torch.tensor([fim_ids], dtype=torch.long))
        assert torch.isfinite(fim_logits).all()
    print(f"  [PASS] FIM forward on reloaded I8 safetensors OK (ids={fim_ids})")
    print("[self-test] export_v3_safetensors.py SELF-TEST PASSED!")


def main(argv: Optional[Sequence[str]] = None) -> int:
    p = argparse.ArgumentParser(description="Export & Verify TypeNeo-LM v3 Safetensors")
    p.add_argument("--self-test", action="store_true")
    p.add_argument("--ckpt", type=Path, default=None, help="PyTorch checkpoint .pt from distill_train.py")
    p.add_argument("--quant", choices=("I8", "Q4_0"), default="I8")
    p.add_argument("--output", "-o", type=Path, default=None)
    p.add_argument("--verify", type=Path, default=None, help="Verify an existing typeneo-lm-v3 safetensors file")
    args = p.parse_args(argv)

    did = False
    if args.self_test:
        run_self_test()
        did = True

    if args.ckpt:
        if not args.output:
            p.error("--ckpt requires --output")
        ckpt = torch.load(args.ckpt, map_location="cpu", weights_only=False)
        cfg = TypeNeoV3Config(**ckpt["config"])
        model = TypeNeoLMv3(cfg).eval()
        model.load_state_dict(ckpt["state_dict"])
        res = export_model_to_v3_safetensors(model, ckpt["vocab"], args.output, quant_type=args.quant)
        print(json.dumps(res, indent=2))
        did = True

    if args.verify:
        m, tok, meta = load_v3_safetensors_as_model(args.verify)
        print(
            f"Verified typeneo-lm-v3 safetensors: format={meta['format']}, quant={meta['quant_type']}, "
            f"vocab={tok.vocab_size}, layers={m.cfg.n_layer}, embd={m.cfg.n_embd}, heads={m.cfg.n_head}/{m.cfg.n_kv_head}"
        )
        did = True

    if not did:
        p.print_help()
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
