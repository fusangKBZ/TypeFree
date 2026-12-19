#!/usr/bin/env python3
"""Production GPU Pretrainer & Failure-Driven Distillation Trainer for TypeNeo-LM v3.

Hardened for unattended Google AI Pro Colab (L4 24GB / A100 40-80GB / T4 16GB):
  1. High-throughput `uint16` Packed Memmap Mode (`--train-bin` / `--val-bin`):
       - Zero-copy `np.memmap`, exact `<pad>` & `<eos> -> <bos>` cross-doc loss masking
       - Auto GPU profiling (BF16/FP16+GradScaler, `context`-scaled micro-batch to prevent OOM
         on `v3-base-60m`, TF32, `torch.compile`, zero per-microbatch `.item()` GPU syncs)
       - Exact deterministic `ResumableShuffleSampler` across multi-epoch runs (e.g. `epochs=1.5`)
       - Local-tmp staged + `fsync` + `os.replace` atomic Google Drive checkpoints (`latest.pt` + `best.pt`)
       - `best_val_ce` reconciled against `best.pt` on resume; `GradScaler` state preserved
       - NaN/Inf divergence guard (aborts after 5 consecutive non-finite steps without corrupting `latest.pt`)
       - Uncompiled `unwrap_model` validation with GPU-invariant block budget (`--val-blocks`) and
         vectorized `cummax` sliced `fim_ce` (zero `.item()` sync loops, zero extra 2 GiB allocations)
       - Optional automatic dual export (`I8` ~30 MiB & `Q4_0` ~18.6 MiB) + round-trip verification
  2. Legacy / Replay JSONL Mode (`--train-jsonl` + `--replay-jsonl`):
       - Full compatibility with `LocalReplayCollector` oversampling & sparse Top-K teacher KD.

Usage:
  python -B scripts/lm_v3/distill_train.py --self-test
  python -B scripts/lm_v3/distill_train.py --preset v3-small-30m \\
      --train-bin data/stage1_train.bin --val-bin data/stage1_val.bin \\
      --tokenizer data/tokenizer.json --out-dir runs/stage1 --resume-auto
"""

from __future__ import annotations

import argparse
from collections import Counter
import json
import math
import os
from pathlib import Path
import random
import shutil
import sys
import tempfile
import time
from typing import Dict, Iterator, List, Optional, Sequence, Tuple

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F
from torch.utils.data import DataLoader, Dataset, Sampler, WeightedRandomSampler

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from lm_v3.export_v3_safetensors import (
        export_model_to_v3_safetensors,
        load_v3_safetensors_as_model,
    )
    from lm_v3.model import PRESET_CONFIGS, TypeNeoLMv3, TypeNeoV3Config
    from lm_v3.tokenizer import (
        BOS_ID,
        EOS_ID,
        FIM_MID_ID,
        HybridImeTokenizer,
        PAD_ID,
        build_hybrid_vocab_from_repo,
        build_tiny_test_tokenizer,
    )
else:
    from .export_v3_safetensors import (
        export_model_to_v3_safetensors,
        load_v3_safetensors_as_model,
    )
    from .model import PRESET_CONFIGS, TypeNeoLMv3, TypeNeoV3Config
    from .tokenizer import (
        BOS_ID,
        EOS_ID,
        FIM_MID_ID,
        HybridImeTokenizer,
        PAD_ID,
        build_hybrid_vocab_from_repo,
        build_tiny_test_tokenizer,
    )

# Dynamic oversampling multipliers by failure reason from LocalReplayCollector
FAILURE_REASON_WEIGHTS: Dict[str, float] = {
    "undo_correction": 4.5,
    "page_flip": 3.5,
    "reading_cut": 3.0,
    "oral_particle": 3.5,
    "two_char_combo": 3.5,
    "tech_mixed": 3.0,
    "entity_oov": 3.0,
    "default_replay": 2.5,
}

# Clean non-benchmark IME disambiguation sanity probes (NEVER overlaps seed_cases.jsonl!)
IME_SANITY_PROBES: Tuple[Tuple[str, str, str, str], ...] = (
    ("empty_ctx_start", "", "请各位同事", "晴各味同室"),
    ("nopunct_oral", "你好请问", "这附近有地铁吗", "者附近由地贴马"),
    ("spoken_oral", "你明天有空一起", "吃饭吗", "吃翻马"),
    ("formal_work", "请各位同事在周五前提交", "季度总结报告", "嫉妒总杰宝高"),
    ("tech_mixed", "刚才在服务器上用Docker", "部署了一套接口", "不熟了一逃界口"),
    ("after_cursor_fim", "我们计划下个月去|旅游一周", "杭州西湖", "航州稀胡"),
)


# ---------------------------------------------------------------------------
# GPU Profiling, Resumable Sampler & Drive-Safe Atomic Checkpointing
# ---------------------------------------------------------------------------

def resolve_gpu_profile(
    profile: str,
    device: torch.device,
    context: int = 256,
    batch_size_override: Optional[int] = None,
    grad_accum_override: Optional[int] = None,
    no_compile: bool = False,
) -> Dict[str, object]:
    """Choose optimal BF16/FP16, context-scaled micro-batch, grad_accum, and compile settings."""
    if device.type != "cuda" or profile == "cpu":
        return {
            "name": "cpu",
            "gpu_name": "CPU",
            "vram_gb": 0.0,
            "amp_dtype": None,
            "use_grad_scaler": False,
            "micro_batch": batch_size_override or 8,
            "grad_accum": grad_accum_override or 1,
            "use_compile": False,
            "use_tf32": False,
            "auto_grad_ckpt": False,
            "est_cu_per_hr": 0.0,
        }

    props = torch.cuda.get_device_properties(device)
    gpu_name = props.name
    vram_gb = props.total_memory / float(1024 ** 3)
    bf16_ok = torch.cuda.is_bf16_supported()
    g_upper = gpu_name.upper()

    if profile == "auto":
        if "A100" in g_upper or "H100" in g_upper or vram_gb >= 36.0:
            chosen = "a100"
        elif ("L4" in g_upper or "A10" in g_upper or "4090" in g_upper or "3090" in g_upper or vram_gb >= 20.0) and bf16_ok:
            chosen = "l4"
        else:
            chosen = "t4"
    else:
        chosen = profile

    if chosen == "a100":
        cfg = {
            "name": "a100",
            "amp_dtype": torch.bfloat16 if bf16_ok else torch.float16,
            "use_grad_scaler": not bf16_ok,
            "micro_batch": 128,
            "grad_accum": 4,
            "use_compile": True,
            "use_tf32": True,
            "est_cu_per_hr": 14.0,
        }
    elif chosen == "l4":
        cfg = {
            "name": "l4",
            "amp_dtype": torch.bfloat16 if bf16_ok else torch.float16,
            "use_grad_scaler": not bf16_ok,
            "micro_batch": 64,
            "grad_accum": 8,
            "use_compile": True,
            "use_tf32": True,
            "est_cu_per_hr": 2.0,
        }
    else:
        cfg = {
            "name": "t4",
            "amp_dtype": torch.float16,
            "use_grad_scaler": True,
            "micro_batch": 32,
            "grad_accum": 16,
            "use_compile": False,
            "use_tf32": False,
            "est_cu_per_hr": 1.5,
        }

    # Prevent OOM on longer-context presets (e.g. v3-base-60m ctx=512) while keeping tokens/step constant
    auto_grad_ckpt = False
    if context > 256:
        scale_down = max(2, context // 256)
        cfg["micro_batch"] = max(8, int(cfg["micro_batch"]) // (scale_down * 2))
        cfg["grad_accum"] = int(cfg["grad_accum"]) * scale_down
        auto_grad_ckpt = True

    if batch_size_override is not None and batch_size_override > 0:
        cfg["micro_batch"] = batch_size_override
    if grad_accum_override is not None and grad_accum_override > 0:
        cfg["grad_accum"] = grad_accum_override
    if no_compile:
        cfg["use_compile"] = False

    cfg["auto_grad_ckpt"] = auto_grad_ckpt
    cfg["gpu_name"] = gpu_name
    cfg["vram_gb"] = round(vram_gb, 1)
    return cfg


def unwrap_model(model: nn.Module) -> TypeNeoLMv3:
    return getattr(model, "_orig_mod", model)  # type: ignore[return-value]


def atomic_torch_save(payload: Dict[str, object], path: Path) -> None:
    """Crash-safe checkpoint write staged on local NVMe `/tmp` first, then copied + fsync + replace.

    Avoids random-seek zip writes directly against Google Drive FUSE mounts.
    """
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_dst = path.with_suffix(path.suffix + ".tmp")
    with tempfile.NamedTemporaryFile(prefix="typeneo_ckpt_", suffix=".pt", delete=False) as tfp:
        local_tmp = Path(tfp.name)
    try:
        torch.save(payload, local_tmp)
        shutil.copyfile(local_tmp, tmp_dst)
        with tmp_dst.open("rb+") as dfp:
            dfp.flush()
            os.fsync(dfp.fileno())
        os.replace(tmp_dst, path)
    finally:
        if local_tmp.exists():
            local_tmp.unlink()


class ResumableShuffleSampler(Sampler[int]):
    """Deterministic multi-epoch shuffle sampler that resumes cleanly at exact `start_sample`."""

    def __init__(self, data_len: int, seed: int = 42, start_sample: int = 0) -> None:
        self.data_len = max(1, data_len)
        self.seed = seed
        self.epoch = start_sample // self.data_len
        self.offset = start_sample % self.data_len

    def __iter__(self) -> Iterator[int]:
        rng = np.random.default_rng(self.seed + self.epoch)
        perm = rng.permutation(self.data_len)
        if self.offset > 0:
            perm = perm[self.offset :]
            self.offset = 0
        self.epoch += 1
        return iter(perm.tolist())

    def __len__(self) -> int:
        return max(1, self.data_len - self.offset)


# ---------------------------------------------------------------------------
# Packed uint16 Memmap Dataset & Loss (Vectorized FIM + Zero Per-Micro Sync)
# ---------------------------------------------------------------------------

class PackedMemmapDataset(Dataset):
    """Zero-copy memory-mapped dataset over `uint16` fixed-context blocks."""

    def __init__(self, bin_path: Path, context: int) -> None:
        self.bin_path = Path(bin_path)
        self.context = context
        size_bytes = self.bin_path.stat().st_size
        n_uint16 = size_bytes // 2
        self.num_blocks = n_uint16 // context
        if self.num_blocks <= 0:
            raise ValueError(f"Memmap file {bin_path} has 0 complete blocks of length {context}")
        self._data: Optional[np.memmap] = None

    def _ensure_open(self) -> np.memmap:
        if self._data is None:
            self._data = np.memmap(self.bin_path, dtype=np.uint16, mode="r", shape=(self.num_blocks, self.context))
        return self._data

    def close(self) -> None:
        if self._data is not None:
            mm = getattr(self._data, "_mmap", None)
            if mm is not None:
                mm.close()
            self._data = None

    def __len__(self) -> int:
        return self.num_blocks

    def __getitem__(self, idx: int) -> torch.Tensor:
        mm = self._ensure_open()
        return torch.from_numpy(np.array(mm[idx], dtype=np.int64))


def compute_packed_loss(
    logits: torch.Tensor,
    aux_logits: Optional[torch.Tensor],
    input_ids: torch.Tensor,
    aux_next2_weight: float = 0.15,
    compute_fim_metric: bool = False,
) -> Tuple[torch.Tensor, torch.Tensor, torch.Tensor, Optional[torch.Tensor]]:
    """Compute fused CE + aux_next2 loss returning GPU scalar tensors (zero CPU sync on train path)."""
    B, T, V = logits.shape
    prev_tok = input_ids[:, :-1]
    targets = input_ids[:, 1:]

    # Mask out PAD targets AND transitions starting at EOS_ID (never predict next doc across EOS!)
    valid = (targets != PAD_ID) & (prev_tok != EOS_ID)
    masked_targets = torch.where(valid, targets, torch.full_like(targets, -100))

    ce_loss = F.cross_entropy(
        logits[:, :-1, :].reshape(-1, V),
        masked_targets.reshape(-1),
        ignore_index=-100,
    )

    aux_loss = torch.zeros((), device=logits.device, dtype=ce_loss.dtype)
    if aux_logits is not None and aux_next2_weight > 0.0 and T >= 3:
        aux_targets = input_ids[:, 2:]
        aux_valid = (
            (aux_targets != PAD_ID)
            & (input_ids[:, :-2] != EOS_ID)
            & (input_ids[:, 1:-1] != EOS_ID)
        )
        aux_masked = torch.where(aux_valid, aux_targets, torch.full_like(aux_targets, -100))
        aux_loss = F.cross_entropy(
            aux_logits[:, :-2, :].reshape(-1, V),
            aux_masked.reshape(-1),
            ignore_index=-100,
        )

    total = ce_loss + aux_next2_weight * aux_loss

    fim_ce: Optional[torch.Tensor] = None
    if compute_fim_metric:
        # Vectorized O(1)-sync FIM middle span mask & sliced CE (no Python loop, no extra full-matrix CE)
        with torch.no_grad():
            is_mid = (prev_tok == FIM_MID_ID)
            is_eos = (prev_tok == EOS_ID)
            pos_idx = torch.arange(T - 1, device=prev_tok.device).unsqueeze(0).expand(B, -1)
            last_evt = torch.where(is_mid | is_eos, pos_idx, torch.full_like(pos_idx, -1)).cummax(dim=1).values
            in_fim = (last_evt >= 0) & is_mid.gather(1, last_evt.clamp_min(0)) & valid
            if bool(in_fim.any().item()):
                fim_ce = F.cross_entropy(logits[:, :-1, :][in_fim], targets[in_fim])

    return total, ce_loss.detach(), aux_loss.detach(), fim_ce


@torch.no_grad()
def evaluate_memmap_val(
    model: nn.Module,
    val_ds: PackedMemmapDataset,
    device: torch.device,
    batch_size: int,
    amp_dtype: Optional[torch.dtype],
    use_aux_next2: bool,
    aux_next2_weight: float,
    val_blocks: int = 3072,
) -> Dict[str, float]:
    """Compute GPU-invariant validation CE, PPL, FIM-middle CE, and aux_next2 CE on uncompiled model."""
    raw_model = unwrap_model(model)
    was_training = raw_model.training
    raw_model.eval()
    eff_bs = min(batch_size, len(val_ds))
    max_batches = max(1, math.ceil(min(val_blocks, len(val_ds)) / max(1, eff_bs)))
    loader = DataLoader(val_ds, batch_size=eff_bs, shuffle=False, drop_last=False)

    tot_ce = 0.0
    tot_aux = 0.0
    tot_fim = 0.0
    n_batches = 0
    n_fim = 0
    for b_idx, batch_ids in enumerate(loader):
        if b_idx >= max_batches:
            break
        input_ids = batch_ids.to(device, non_blocking=True)
        if amp_dtype is not None and device.type == "cuda":
            with torch.amp.autocast("cuda", dtype=amp_dtype):
                logits, aux_logits = raw_model(input_ids, return_aux_next2=use_aux_next2)
                _, ce_t, aux_t, fim_t = compute_packed_loss(
                    logits, aux_logits, input_ids,
                    aux_next2_weight=aux_next2_weight,
                    compute_fim_metric=True,
                )
        else:
            logits, aux_logits = raw_model(input_ids, return_aux_next2=use_aux_next2)
            _, ce_t, aux_t, fim_t = compute_packed_loss(
                logits, aux_logits, input_ids,
                aux_next2_weight=aux_next2_weight,
                compute_fim_metric=True,
            )
        tot_ce += float(ce_t.item())
        tot_aux += float(aux_t.item())
        n_batches += 1
        if fim_t is not None:
            tot_fim += float(fim_t.item())
            n_fim += 1

    if was_training:
        raw_model.train()

    mean_ce = tot_ce / max(1, n_batches)
    out = {
        "val_ce": mean_ce,
        "val_ppl": math.exp(min(20.0, mean_ce)),
        "val_aux": tot_aux / max(1, n_batches),
    }
    if n_fim > 0:
        out["val_fim_ce"] = tot_fim / float(n_fim)
    return out


@torch.no_grad()
def run_ime_probes(
    model: nn.Module,
    tok: HybridImeTokenizer,
    device: torch.device,
    amp_dtype: Optional[torch.dtype],
) -> Dict[str, float]:
    """Measure conditional log-prob margin (`good - bad`) on non-benchmark IME sanity pairs."""
    raw_model = unwrap_model(model)
    was_training = raw_model.training
    raw_model.eval()
    margins: Dict[str, float] = {}

    def score_continuation(prefix_spec: str, cont: str) -> float:
        if "|" in prefix_spec:
            pre, suf = prefix_spec.split("|", 1)
            ids, start_idx = tok.encode_fim(pre, suf, cont, add_eos=False)
        else:
            pre_ids = tok.encode(prefix_spec, add_bos=True)
            cont_ids = tok.encode(cont, add_bos=False)
            start_idx = len(pre_ids)
            ids = pre_ids + cont_ids
        if len(ids) <= start_idx or len(ids) > raw_model.cfg.context:
            return float("nan")
        seq = torch.tensor([ids], dtype=torch.long, device=device)
        if amp_dtype is not None and device.type == "cuda":
            with torch.amp.autocast("cuda", dtype=amp_dtype):
                logits, _ = raw_model(seq, return_aux_next2=False)
        else:
            logits, _ = raw_model(seq, return_aux_next2=False)
        lp = F.log_softmax(logits[0].float(), dim=-1)
        scores = [float(lp[pos - 1, ids[pos]].item()) for pos in range(start_idx, len(ids))]
        return sum(scores) / max(1, len(scores))

    for name, pre_spec, good, bad in IME_SANITY_PROBES:
        sg = score_continuation(pre_spec, good)
        sb = score_continuation(pre_spec, bad)
        if math.isfinite(sg) and math.isfinite(sb):
            margins[name] = round(sg - sb, 3)

    if was_training:
        raw_model.train()
    return margins


# ---------------------------------------------------------------------------
# Legacy JSONL + Sparse Teacher KD Path (Kept 100% Backwards-Compatible)
# ---------------------------------------------------------------------------

class DistillSample:
    __slots__ = ("text", "weight", "source", "teacher_topk")

    def __init__(
        self,
        text: str,
        weight: float = 1.0,
        source: str = "corpus",
        teacher_topk: Optional[List[Dict[str, List[float]]]] = None,
    ) -> None:
        self.text = text
        self.weight = weight
        self.source = source
        self.teacher_topk = teacher_topk


def load_training_samples(
    corpus_paths: Sequence[Path],
    replay_paths: Sequence[Path] = (),
    replay_oversample: float = 3.0,
) -> Tuple[List[DistillSample], Dict[str, int]]:
    samples: List[DistillSample] = []
    source_counts: Counter = Counter()

    for cp in corpus_paths:
        if not cp.is_file():
            continue
        for line in cp.read_text(encoding="utf-8-sig").splitlines():
            s = line.strip()
            if not s:
                continue
            row = json.loads(s)
            text = str(row.get("text") or "").strip()
            if len(text) < 2:
                continue
            domain = str(row.get("domain") or "general")
            wt = float(row.get("weight", 1.0))
            topk = row.get("teacher_topk")
            samples.append(DistillSample(text=text, weight=max(0.1, wt), source=domain, teacher_topk=topk))
            source_counts[domain] += 1

    for rp in replay_paths:
        if not rp.is_file():
            continue
        for line in rp.read_text(encoding="utf-8-sig").splitlines():
            s = line.strip()
            if not s:
                continue
            row = json.loads(s)
            pre = str(row.get("precedingContext") or row.get("prefix_context") or "").strip()
            exp = str(row.get("expectedText") or row.get("gold") or "").strip()
            suf = str(row.get("afterContext") or row.get("suffix_context") or "").strip()
            text = (pre + exp + suf).strip()
            if len(text) < 2:
                continue
            reason = str(row.get("reason") or row.get("axisHint") or row.get("subtag") or "default_replay").lower()
            mult = FAILURE_REASON_WEIGHTS.get(reason, FAILURE_REASON_WEIGHTS["default_replay"])
            eff_wt = max(1.0, replay_oversample * (mult / 2.5))
            samples.append(DistillSample(text=text, weight=eff_wt, source=f"replay:{reason}"))
            source_counts[f"replay:{reason}"] += 1

    return samples, dict(source_counts)


class FimDistillDataset(Dataset):
    def __init__(
        self,
        samples: Sequence[DistillSample],
        tokenizer: HybridImeTokenizer,
        max_seq_len: int,
        fim_prob: float = 0.20,
        seed: int = 42,
    ) -> None:
        self.samples = list(samples)
        self.tok = tokenizer
        self.max_seq_len = max_seq_len
        self.fim_prob = fim_prob
        self.rng = random.Random(seed)

    def __len__(self) -> int:
        return len(self.samples)

    def __getitem__(self, idx: int) -> Dict[str, object]:
        s = self.samples[idx]
        text = s.text
        use_fim = (s.teacher_topk is None) and (len(text) >= 6) and (self.rng.random() < self.fim_prob)
        if use_fim:
            n = len(text)
            mid_len = self.rng.randint(2, max(2, min(12, n // 2)))
            start = self.rng.randint(1, max(1, n - mid_len - 1))
            pre = text[:start]
            mid = text[start : start + mid_len]
            suf = text[start + mid_len : start + mid_len + 32]
            ids, _ = self.tok.encode_fim(pre, suf, mid, add_eos=True)
        else:
            ids = self.tok.encode(text, add_bos=True, add_eos=True)

        ids = ids[: self.max_seq_len]
        if len(ids) < 3:
            ids = [self.tok.bos_id, self.tok.unk_id, self.tok.eos_id]
        return {"ids": ids, "teacher_topk": s.teacher_topk}


def collate_distill_batch(batch: Sequence[Dict[str, object]], max_seq_len: int) -> Dict[str, object]:
    max_len = min(max_seq_len, max(len(x["ids"]) for x in batch))  # type: ignore[arg-type]
    B = len(batch)
    input_ids = torch.full((B, max_len), PAD_ID, dtype=torch.long)
    loss_mask = torch.zeros((B, max_len), dtype=torch.float32)
    teacher_list: List[Optional[List[Dict[str, List[float]]]]] = []

    for b, item in enumerate(batch):
        ids: List[int] = item["ids"]  # type: ignore[assignment]
        L = min(len(ids), max_len)
        input_ids[b, :L] = torch.tensor(ids[:L], dtype=torch.long)
        loss_mask[b, :L] = 1.0
        teacher_list.append(item.get("teacher_topk"))  # type: ignore[arg-type]

    return {"input_ids": input_ids, "loss_mask": loss_mask, "teacher_topk": teacher_list}


def compute_distill_loss(
    logits: torch.Tensor,
    aux_logits: Optional[torch.Tensor],
    input_ids: torch.Tensor,
    loss_mask: torch.Tensor,
    teacher_topk: Sequence[Optional[List[Dict[str, List[float]]]]],
    kd_alpha: float = 0.5,
    kd_temp: float = 1.5,
    aux_next2_weight: float = 0.15,
) -> Tuple[torch.Tensor, Dict[str, float]]:
    B, T, V = logits.shape
    shift_logits = logits[:, :-1, :].contiguous()
    shift_targets = input_ids[:, 1:].contiguous()
    shift_mask = loss_mask[:, 1:].contiguous()

    per_tok_ce = F.cross_entropy(
        shift_logits.view(-1, V),
        shift_targets.view(-1),
        reduction="none",
    ).view(B, T - 1)
    denom = shift_mask.sum().clamp_min(1.0)
    ce_loss = (per_tok_ce * shift_mask).sum() / denom

    kd_loss = torch.zeros((), device=logits.device, dtype=torch.float32)
    kd_count = 0
    if kd_alpha > 0.0:
        for b, t_rows in enumerate(teacher_topk):
            if not t_rows:
                continue
            lim = min(len(t_rows), T - 1)
            for pos in range(lim):
                if shift_mask[b, pos].item() <= 0.0:
                    continue
                entry = t_rows[pos]
                t_ids = entry.get("ids")
                t_lgs = entry.get("logits")
                if not t_ids or not t_lgs or len(t_ids) != len(t_lgs):
                    continue
                idx_t = torch.tensor(t_ids, dtype=torch.long, device=logits.device)
                t_prob = F.softmax(torch.tensor(t_lgs, dtype=torch.float32, device=logits.device) / kd_temp, dim=-1)
                s_logp = F.log_softmax(shift_logits[b, pos, idx_t].float() / kd_temp, dim=-1)
                kd_loss = kd_loss + F.kl_div(s_logp, t_prob, reduction="sum") * (kd_temp * kd_temp)
                kd_count += 1
        if kd_count > 0:
            kd_loss = kd_loss / float(kd_count)

    aux_loss = torch.zeros((), device=logits.device, dtype=torch.float32)
    if aux_logits is not None and aux_next2_weight > 0.0 and T >= 3:
        aux_shift = aux_logits[:, :-2, :].contiguous()
        aux_targets = input_ids[:, 2:].contiguous()
        aux_mask = loss_mask[:, 2:].contiguous()
        per_tok_aux = F.cross_entropy(
            aux_shift.view(-1, V),
            aux_targets.view(-1),
            reduction="none",
        ).view(B, T - 2)
        aux_loss = (per_tok_aux * aux_mask).sum() / aux_mask.sum().clamp_min(1.0)

    if kd_count > 0:
        total = (1.0 - kd_alpha) * ce_loss + kd_alpha * kd_loss + aux_next2_weight * aux_loss
    else:
        total = ce_loss + aux_next2_weight * aux_loss

    stats = {
        "total": float(total.detach().item()),
        "ce": float(ce_loss.detach().item()),
        "kd": float(kd_loss.detach().item()),
        "aux": float(aux_loss.detach().item()),
    }
    return total, stats


def cosine_lr(step: int, total_steps: int, base_lr: float, warmup_steps: int, min_lr_ratio: float = 0.1) -> float:
    if step < warmup_steps:
        return base_lr * float(step + 1) / float(max(1, warmup_steps))
    progress = float(step - warmup_steps) / float(max(1, total_steps - warmup_steps))
    progress = min(1.0, max(0.0, progress))
    cosine = 0.5 * (1.0 + math.cos(math.pi * progress))
    return base_lr * (min_lr_ratio + (1.0 - min_lr_ratio) * cosine)


# ---------------------------------------------------------------------------
# High-Throughput Memmap Training Loop (Google AI Pro Colab L4 / A100 Ready)
# ---------------------------------------------------------------------------

def train_memmap_loop(
    cfg: TypeNeoV3Config,
    tokenizer: HybridImeTokenizer,
    train_bin: Path,
    val_bin: Optional[Path],
    out_dir: Path,
    steps: int = 0,
    epochs: float = 1.0,
    batch_size: Optional[int] = None,
    grad_accum: Optional[int] = None,
    lr: float = 6e-4,
    min_lr_ratio: float = 0.1,
    warmup_steps: int = 500,
    aux_next2_weight: float = 0.15,
    grad_checkpointing: bool = False,
    gpu_profile: str = "auto",
    no_compile: bool = False,
    device_str: str = "auto",
    resume_auto: bool = False,
    init_from_ckpt: Optional[Path] = None,
    eval_every: int = 250,
    save_every: int = 1000,
    log_every: int = 25,
    val_blocks: int = 3072,
    num_workers: int = 2,
    export_dir: Optional[Path] = None,
    export_prefix: str = "typeneo_v3_small",
    export_quants: Sequence[str] = (),
    seed: int = 42,
) -> Dict[str, object]:
    torch.manual_seed(seed)
    random.seed(seed)
    np.random.seed(seed)

    device = torch.device("cuda" if (device_str == "auto" and torch.cuda.is_available()) else (
        "cpu" if device_str == "auto" else device_str
    ))
    prof = resolve_gpu_profile(
        gpu_profile, device,
        context=cfg.context,
        batch_size_override=batch_size,
        grad_accum_override=grad_accum,
        no_compile=no_compile,
    )
    if prof["use_tf32"] and device.type == "cuda":
        torch.backends.cuda.matmul.allow_tf32 = True
        torch.backends.cudnn.allow_tf32 = True

    micro_batch = int(prof["micro_batch"])
    accum_steps = int(prof["grad_accum"])
    amp_dtype = prof["amp_dtype"]
    use_scaler = bool(prof["use_grad_scaler"])
    use_compile = bool(prof["use_compile"])
    est_cu_hr = float(prof["est_cu_per_hr"])
    eff_grad_ckpt = grad_checkpointing or bool(prof["auto_grad_ckpt"])

    cfg.vocab_size = tokenizer.vocab_size
    train_ds = PackedMemmapDataset(train_bin, context=cfg.context)
    val_ds = PackedMemmapDataset(val_bin, context=cfg.context) if (val_bin and val_bin.is_file()) else None

    eff_micro = min(micro_batch, len(train_ds))
    tokens_per_step = eff_micro * accum_steps * cfg.context
    if steps <= 0:
        total_train_tokens = len(train_ds) * cfg.context
        steps = max(1, int(round(epochs * total_train_tokens / max(1, tokens_per_step))))

    warmup_eff = min(warmup_steps, max(1, steps // 10))
    out_dir.mkdir(parents=True, exist_ok=True)
    tokenizer.save(out_dir / "tokenizer.json")

    raw_model = TypeNeoLMv3(cfg).to(device)
    raw_model.grad_checkpointing = eff_grad_ckpt

    latest_ckpt_p = out_dir / "latest.pt"
    best_ckpt_p = out_dir / "best.pt"
    final_ckpt_p = out_dir / "typeneo_v3_ckpt.pt"
    start_step = 0
    tokens_seen = 0
    best_val_ce = float("inf")
    resumed_ckpt: Optional[Dict[str, object]] = None

    # Reconcile best_val_ce with best.pt so saving less often than eval can NEVER overwrite a better best.pt!
    if best_ckpt_p.is_file():
        try:
            b_meta = torch.load(best_ckpt_p, map_location="cpu", weights_only=False)
            b_val = float(b_meta.get("best_val_ce", float("inf")))
            if math.isfinite(b_val):
                best_val_ce = min(best_val_ce, b_val)
            del b_meta
        except Exception as exc:
            print(f"[train] WARN: could not inspect existing best.pt ({exc})")

    if resume_auto and latest_ckpt_p.is_file():
        resumed_ckpt = torch.load(latest_ckpt_p, map_location="cpu", weights_only=False)
        raw_model.load_state_dict(resumed_ckpt["state_dict"])  # type: ignore[arg-type]
        start_step = int(resumed_ckpt.get("step", 0))
        tokens_seen = int(resumed_ckpt.get("tokens_seen", start_step * tokens_per_step))
        ckpt_best = float(resumed_ckpt.get("best_val_ce", float("inf")))
        if math.isfinite(ckpt_best):
            best_val_ce = min(best_val_ce, ckpt_best)
        print(f"[train] Auto-resumed from {latest_ckpt_p} at step {start_step}/{steps} (best_val_ce={best_val_ce:.4f})")
    elif init_from_ckpt is not None and init_from_ckpt.is_file():
        init_ckpt = torch.load(init_from_ckpt, map_location="cpu", weights_only=False)
        raw_model.load_state_dict(init_ckpt["state_dict"])
        del init_ckpt
        print(f"[train] Initialized model weights from {init_from_ckpt} (fresh Stage 2 schedule)")

    initial_loss: Optional[float] = None
    last_loss: Optional[float] = None
    last_val_metrics: Dict[str, float] = {}

    if start_step >= steps:
        print(f"[train] Already completed {start_step}/{steps} steps; skipping training loop (checking export).")
        resumed_ckpt = None
    else:
        decay_params = [p for _, p in raw_model.named_parameters() if p.requires_grad and p.ndim >= 2]
        no_decay_params = [p for _, p in raw_model.named_parameters() if p.requires_grad and p.ndim < 2]
        adamw_kwargs: Dict[str, object] = {"lr": lr, "betas": (0.9, 0.95), "eps": 1e-8}
        if device.type == "cuda":
            adamw_kwargs["fused"] = True
        try:
            optimizer = torch.optim.AdamW(
                [
                    {"params": decay_params, "weight_decay": 0.1},
                    {"params": no_decay_params, "weight_decay": 0.0},
                ],
                **adamw_kwargs,
            )
        except (TypeError, RuntimeError):
            adamw_kwargs.pop("fused", None)
            optimizer = torch.optim.AdamW(
                [
                    {"params": decay_params, "weight_decay": 0.1},
                    {"params": no_decay_params, "weight_decay": 0.0},
                ],
                **adamw_kwargs,
            )

        scaler = torch.amp.GradScaler("cuda", enabled=use_scaler) if device.type == "cuda" else None
        if resumed_ckpt is not None:
            if "optimizer" in resumed_ckpt:
                optimizer.load_state_dict(resumed_ckpt["optimizer"])  # type: ignore[arg-type]
            if scaler is not None and use_scaler and "scaler" in resumed_ckpt:
                scaler.load_state_dict(resumed_ckpt["scaler"])  # type: ignore[arg-type]
            resumed_ckpt = None  # Free ~375 MB CPU RAM before training starts

        model: nn.Module = raw_model
        if use_compile and hasattr(torch, "compile"):
            try:
                model = torch.compile(raw_model)  # type: ignore[assignment]
                print("[train] torch.compile enabled")
            except Exception as exc:
                print(f"[train] WARN: torch.compile skipped ({exc})")

        print(
            f"[train] GPU={prof['gpu_name']} ({prof['vram_gb']}GB, profile={prof['name']}) | "
            f"params={raw_model.parameter_count()/1e6:.2f}M | steps={steps} (start={start_step}) | "
            f"micro={eff_micro} x accum={accum_steps} = {tokens_per_step:,} tok/step | "
            f"amp={amp_dtype} | grad_ckpt={eff_grad_ckpt} | train_blocks={len(train_ds):,}"
        )

        start_sample = start_step * eff_micro * accum_steps
        sampler = ResumableShuffleSampler(len(train_ds), seed=seed, start_sample=start_sample)
        loader = DataLoader(
            train_ds,
            batch_size=eff_micro,
            sampler=sampler,
            drop_last=(len(train_ds) >= eff_micro),
            num_workers=num_workers if device.type == "cuda" else 0,
            pin_memory=(device.type == "cuda"),
            persistent_workers=(num_workers > 0 and device.type == "cuda"),
        )

        def make_ckpt_payload(cur_step: int, cur_tokens: int, cur_best_val: float, include_opt: bool = True) -> Dict[str, object]:
            pl: Dict[str, object] = {
                "config": cfg.to_dict(),
                "state_dict": unwrap_model(model).state_dict(),
                "vocab": tokenizer.vocab,
                "step": cur_step,
                "steps": steps,
                "tokens_seen": cur_tokens,
                "best_val_ce": cur_best_val,
            }
            if include_opt:
                pl["optimizer"] = optimizer.state_dict()
                if scaler is not None and use_scaler:
                    pl["scaler"] = scaler.state_dict()
            return pl

        use_aux = bool(cfg.use_aux_next2 and aux_next2_weight > 0.0)
        metrics_path = out_dir / "metrics.jsonl"
        model.train()
        it = iter(loader)
        t_start = time.time()
        t_window = t_start
        tok_window = 0
        nonfinite_streak = 0

        for step in range(start_step, steps):
            cur_lr = cosine_lr(step, steps, lr, warmup_eff, min_lr_ratio=min_lr_ratio)
            for pg in optimizer.param_groups:
                pg["lr"] = cur_lr

            optimizer.zero_grad(set_to_none=True)
            acc_total_t = torch.zeros((), device=device, dtype=torch.float32)
            acc_ce_t = torch.zeros((), device=device, dtype=torch.float32)
            acc_aux_t = torch.zeros((), device=device, dtype=torch.float32)

            for _ in range(accum_steps):
                try:
                    batch_ids = next(it)
                except StopIteration:
                    it = iter(loader)
                    batch_ids = next(it)

                input_ids = batch_ids.to(device, non_blocking=True)
                if amp_dtype is not None and device.type == "cuda":
                    with torch.amp.autocast("cuda", dtype=amp_dtype):
                        logits, aux_logits = model(input_ids, return_aux_next2=use_aux)
                        loss, ce_t, aux_t, _ = compute_packed_loss(
                            logits, aux_logits, input_ids, aux_next2_weight=aux_next2_weight
                        )
                        scaled_loss = loss / float(accum_steps)
                else:
                    logits, aux_logits = model(input_ids, return_aux_next2=use_aux)
                    loss, ce_t, aux_t, _ = compute_packed_loss(
                        logits, aux_logits, input_ids, aux_next2_weight=aux_next2_weight
                    )
                    scaled_loss = loss / float(accum_steps)

                if scaler is not None and use_scaler:
                    scaler.scale(scaled_loss).backward()
                else:
                    scaled_loss.backward()

                acc_total_t += loss.detach().float()
                acc_ce_t += ce_t.float()
                acc_aux_t += aux_t.float()
                tokens_seen += int(input_ids.numel())
                tok_window += int(input_ids.numel())

            if scaler is not None and use_scaler:
                scaler.unscale_(optimizer)
                torch.nn.utils.clip_grad_norm_(raw_model.parameters(), 1.0)
                scaler.step(optimizer)
                scaler.update()
            else:
                torch.nn.utils.clip_grad_norm_(raw_model.parameters(), 1.0)
                optimizer.step()

            # Single GPU->CPU sync per optimizer step (not per micro-batch)
            step_total = float((acc_total_t / float(accum_steps)).item())
            step_ce = float((acc_ce_t / float(accum_steps)).item())
            step_aux = float((acc_aux_t / float(accum_steps)).item())

            if not math.isfinite(step_total):
                nonfinite_streak += 1
                print(f"[train] WARN: non-finite loss at step {step + 1} (streak={nonfinite_streak}/5)")
                if nonfinite_streak >= 5:
                    raise RuntimeError(
                        f"Training diverged (5 consecutive non-finite loss steps at step {step + 1}); "
                        f"aborting without overwriting latest.pt."
                    )
                continue
            nonfinite_streak = 0

            if initial_loss is None:
                initial_loss = step_total
            last_loss = step_total
            cur_step = step + 1

            if cur_step == 1 or cur_step % log_every == 0 or cur_step == steps:
                now = time.time()
                dt = max(1e-3, now - t_window)
                tps = tok_window / dt
                elapsed_hr = (now - t_start) / 3600.0
                rem_steps = steps - cur_step
                eta_min = (rem_steps * tokens_per_step / max(1.0, tps)) / 60.0
                est_cu = elapsed_hr * est_cu_hr
                vram_str = ""
                if cur_step == 1 and device.type == "cuda":
                    vram_str = f" | peak_vram={torch.cuda.max_memory_allocated(device)/(1024**3):.2f}GB"
                print(
                    f"step {cur_step:5d}/{steps} | tok={tokens_seen/1e6:7.1f}M | "
                    f"loss={step_total:.4f} (ce={step_ce:.4f}, aux={step_aux:.4f}) | "
                    f"lr={cur_lr:.2e} | {tps/1e3:6.1f}k tok/s | ETA={eta_min:5.1f}m | ~{est_cu:.2f} CU{vram_str}"
                )
                with metrics_path.open("a", encoding="utf-8") as mf:
                    mf.write(json.dumps({
                        "step": cur_step,
                        "tokens_seen": tokens_seen,
                        "loss": round(step_total, 5),
                        "ce": round(step_ce, 5),
                        "aux": round(step_aux, 5),
                        "lr": cur_lr,
                        "tok_per_sec": round(tps, 1),
                    }) + "\n")
                t_window = now
                tok_window = 0

            did_io = False
            is_eval_step = (val_ds is not None) and (cur_step % eval_every == 0 or cur_step == steps)
            if is_eval_step:
                val_m = evaluate_memmap_val(
                    model, val_ds, device,
                    batch_size=eff_micro,
                    amp_dtype=amp_dtype,
                    use_aux_next2=use_aux,
                    aux_next2_weight=aux_next2_weight,
                    val_blocks=val_blocks,
                )
                probes = run_ime_probes(model, tokenizer, device, amp_dtype)
                last_val_metrics = val_m
                fim_str = f", fim_ce={val_m['val_fim_ce']:.4f}" if "val_fim_ce" in val_m else ""
                print(
                    f"  [VAL step {cur_step}] val_ce={val_m['val_ce']:.4f}, val_ppl={val_m['val_ppl']:.2f}"
                    f"{fim_str} | probes(good-bad)={probes}"
                )
                with metrics_path.open("a", encoding="utf-8") as mf:
                    mf.write(json.dumps({"step": cur_step, "val": val_m, "probes": probes}, ensure_ascii=False) + "\n")
                if val_m["val_ce"] < best_val_ce:
                    best_val_ce = val_m["val_ce"]
                    atomic_torch_save(make_ckpt_payload(cur_step, tokens_seen, best_val_ce, include_opt=False), best_ckpt_p)
                    print(f"  [CKPT] New best val_ce={best_val_ce:.4f} -> {best_ckpt_p}")
                did_io = True

            if cur_step % save_every == 0 or cur_step == steps:
                atomic_torch_save(make_ckpt_payload(cur_step, tokens_seen, best_val_ce, include_opt=True), latest_ckpt_p)
                did_io = True

            if did_io:
                # Exclude eval/checkpoint I/O latency from tok/s & ETA window
                t_window = time.time()
                tok_window = 0

        # Persist canonical `typeneo_v3_ckpt.pt` pointing to best (or final)
        if best_ckpt_p.is_file():
            best_pl = torch.load(best_ckpt_p, map_location="cpu", weights_only=False)
            atomic_torch_save(best_pl, final_ckpt_p)
            del best_pl
        else:
            atomic_torch_save(make_ckpt_payload(steps, tokens_seen, best_val_ce, include_opt=False), final_ckpt_p)

    # Ensure `typeneo_v3_ckpt.pt` exists even on completed-stage re-runs
    if not final_ckpt_p.is_file():
        src_p = best_ckpt_p if best_ckpt_p.is_file() else latest_ckpt_p
        if src_p.is_file():
            pl = torch.load(src_p, map_location="cpu", weights_only=False)
            pl.pop("optimizer", None)
            pl.pop("scaler", None)
            atomic_torch_save(pl, final_ckpt_p)
            del pl

    # Automatic dual-format safetensors export + verification (runs even after completed-stage resume!)
    exports: Dict[str, object] = {}
    if export_dir is not None and export_quants:
        export_dir.mkdir(parents=True, exist_ok=True)
        export_ckpt = torch.load(final_ckpt_p, map_location="cpu", weights_only=False)
        export_model = TypeNeoLMv3(TypeNeoV3Config(**export_ckpt["config"])).eval()
        export_model.load_state_dict(export_ckpt["state_dict"])
        for qt in export_quants:
            suffix = "i8" if qt == "I8" else "q4"
            out_st = export_dir / f"{export_prefix}_{suffix}.safetensors"
            info = export_model_to_v3_safetensors(export_model, export_ckpt["vocab"], out_st, quant_type=qt)
            m_chk, tok_chk, meta_chk = load_v3_safetensors_as_model(out_st)
            assert meta_chk["format"] == "typeneo-lm-v3" and meta_chk["quant_type"] == qt
            assert tok_chk.vocab_size == len(export_ckpt["vocab"]) and m_chk.cfg.n_layer == cfg.n_layer
            exports[qt] = info
            print(f"[EXPORT] Verified {qt}: {out_st} ({info['file_size_bytes']/1048576:.2f} MiB)")

    train_ds.close()
    if val_ds is not None:
        val_ds.close()

    return {
        "checkpoint": str(final_ckpt_p),
        "latest_checkpoint": str(latest_ckpt_p),
        "best_checkpoint": str(best_ckpt_p) if best_ckpt_p.is_file() else None,
        "tokenizer": str(out_dir / "tokenizer.json"),
        "device": str(device),
        "gpu_profile": prof["name"],
        "params": raw_model.parameter_count(),
        "steps": steps,
        "tokens_seen": tokens_seen,
        "initial_loss": initial_loss,
        "final_loss": last_loss,
        "best_val_ce": best_val_ce if math.isfinite(best_val_ce) else None,
        "last_val": last_val_metrics,
        "exports": exports,
    }


def train_loop(
    cfg: TypeNeoV3Config,
    tokenizer: HybridImeTokenizer,
    samples: Sequence[DistillSample],
    out_dir: Path,
    steps: int = 1000,
    batch_size: int = 16,
    lr: float = 3e-4,
    warmup_steps: int = 100,
    fim_prob: float = 0.20,
    kd_alpha: float = 0.50,
    kd_temp: float = 1.5,
    aux_next2_weight: float = 0.15,
    grad_checkpointing: bool = False,
    device_str: str = "auto",
    seed: int = 42,
) -> Dict[str, object]:
    """Legacy JSONL + sparse Top-K teacher KD training loop."""
    torch.manual_seed(seed)
    random.seed(seed)

    device = torch.device("cuda" if (device_str == "auto" and torch.cuda.is_available()) else (
        "cpu" if device_str == "auto" else device_str
    ))

    cfg.vocab_size = tokenizer.vocab_size
    model = TypeNeoLMv3(cfg).to(device)
    model.grad_checkpointing = grad_checkpointing

    decay_params = [p for _, p in model.named_parameters() if p.requires_grad and p.ndim >= 2]
    no_decay_params = [p for _, p in model.named_parameters() if p.requires_grad and p.ndim < 2]
    optimizer = torch.optim.AdamW(
        [
            {"params": decay_params, "weight_decay": 0.1},
            {"params": no_decay_params, "weight_decay": 0.0},
        ],
        lr=lr,
        betas=(0.9, 0.95),
    )

    ds = FimDistillDataset(samples, tokenizer, max_seq_len=cfg.context, fim_prob=fim_prob, seed=seed)
    weights = torch.tensor([s.weight for s in samples], dtype=torch.double)
    sampler = WeightedRandomSampler(weights, num_samples=max(len(samples), steps * batch_size), replacement=True)
    loader = DataLoader(
        ds,
        batch_size=min(batch_size, len(samples)),
        sampler=sampler,
        collate_fn=lambda b: collate_distill_batch(b, cfg.context),
    )

    use_amp = device.type == "cuda"
    amp_dtype = torch.bfloat16 if (use_amp and torch.cuda.is_bf16_supported()) else torch.float16

    model.train()
    history: List[Dict[str, float]] = []
    it = iter(loader)
    for step in range(steps):
        try:
            batch = next(it)
        except StopIteration:
            it = iter(loader)
            batch = next(it)

        cur_lr = cosine_lr(step, steps, lr, warmup_steps)
        for pg in optimizer.param_groups:
            pg["lr"] = cur_lr

        input_ids = batch["input_ids"].to(device)  # type: ignore[union-attr]
        loss_mask = batch["loss_mask"].to(device)  # type: ignore[union-attr]
        t_topk = batch["teacher_topk"]             # type: ignore[assignment]

        optimizer.zero_grad(set_to_none=True)
        if use_amp:
            with torch.amp.autocast("cuda", dtype=amp_dtype):
                logits, aux_logits = model(input_ids, return_aux_next2=cfg.use_aux_next2)
                loss, stats = compute_distill_loss(
                    logits, aux_logits, input_ids, loss_mask, t_topk,
                    kd_alpha=kd_alpha, kd_temp=kd_temp, aux_next2_weight=aux_next2_weight,
                )
        else:
            logits, aux_logits = model(input_ids, return_aux_next2=cfg.use_aux_next2)
            loss, stats = compute_distill_loss(
                logits, aux_logits, input_ids, loss_mask, t_topk,
                kd_alpha=kd_alpha, kd_temp=kd_temp, aux_next2_weight=aux_next2_weight,
            )

        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        optimizer.step()
        stats["step"] = float(step + 1)
        stats["lr"] = cur_lr
        history.append(stats)

    out_dir.mkdir(parents=True, exist_ok=True)
    ckpt_path = out_dir / "typeneo_v3_ckpt.pt"
    tok_path = out_dir / "tokenizer.json"
    tokenizer.save(tok_path)
    atomic_torch_save(
        {
            "config": cfg.to_dict(),
            "state_dict": model.state_dict(),
            "vocab": tokenizer.vocab,
            "steps": steps,
        },
        ckpt_path,
    )
    return {
        "checkpoint": str(ckpt_path),
        "tokenizer": str(tok_path),
        "device": str(device),
        "params": model.parameter_count(),
        "initial_loss": history[0]["total"],
        "final_loss": history[-1]["total"],
        "steps": steps,
    }


# ---------------------------------------------------------------------------
# Comprehensive Self-Test (JSONL + Memmap + Resume + Stage1->2 + Dual Export)
# ---------------------------------------------------------------------------

def run_self_test() -> None:
    print("[self-test] Running TypeNeo-LM v3 trainer self-test (JSONL + Memmap + Auto-Resume + Export)...")
    tok = build_tiny_test_tokenizer()
    cfg = TypeNeoV3Config(
        vocab_size=tok.vocab_size,
        n_layer=2,
        n_embd=64,
        n_head=4,
        n_kv_head=2,
        ffn_dim=128,
        context=64,
        sink_tokens=4,
        use_aux_next2=True,
    )
    with tempfile.TemporaryDirectory(prefix="lm_v3_train_") as td:
        tmp = Path(td)
        # 1. Legacy JSONL + Sparse KD + Replay Oversampling check
        corpus_p = tmp / "corpus.jsonl"
        replay_p = tmp / "replay.jsonl"
        sample_ids = tok.encode("推荐您去北京商旅酒店", add_bos=True)
        topk_rows = [
            {"ids": [sample_ids[min(i + 1, len(sample_ids) - 1)], 10, 11], "logits": [4.0, 0.5, -0.5]}
            for i in range(len(sample_ids) - 1)
        ]
        corpus_p.write_text(
            json.dumps({"text": "推荐您去北京商旅酒店", "domain": "formal", "teacher_topk": topk_rows}, ensure_ascii=False) + "\n"
            + json.dumps({"text": "用Cursor打开DeepSeek查一下方案", "domain": "tech"}, ensure_ascii=False) + "\n"
            + json.dumps({"text": "今天晚上我们一起去故宫游玩吧", "domain": "chat"}, ensure_ascii=False) + "\n"
            + json.dumps({"text": "你今天要退房吗我一会儿就到", "domain": "chat"}, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )
        replay_p.write_text(
            json.dumps({"precedingContext": "推荐您去北京", "expectedText": "商旅酒店", "reason": "undo_correction"}, ensure_ascii=False) + "\n"
            + json.dumps({"precedingContext": "你今天要退", "expectedText": "房吗", "reason": "two_char_combo"}, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )
        samples, src_counts = load_training_samples([corpus_p], [replay_p], replay_oversample=4.0)
        assert len(samples) == 6 and "replay:undo_correction" in src_counts
        res1 = train_loop(
            cfg=cfg, tokenizer=tok, samples=samples, out_dir=tmp / "run_jsonl",
            steps=6, batch_size=4, lr=3e-3, warmup_steps=2, fim_prob=0.25,
            kd_alpha=0.5, aux_next2_weight=0.15, grad_checkpointing=True, device_str="cpu",
        )
        assert math.isfinite(res1["final_loss"]) and res1["final_loss"] < res1["initial_loss"]
        print(f"  [PASS] Legacy JSONL + KD + replay: loss {res1['initial_loss']:.3f} -> {res1['final_loss']:.3f}")

        # 2. High-throughput uint16 Memmap + Vectorized FIM + ResumableSampler + Stage1->2 + Export
        train_bin = tmp / "s1_train.bin"
        val_bin = tmp / "s1_val.bin"
        utts = [
            tok.encode("今天晚上我们一起去故宫游玩几个小时呢", add_bos=True, add_eos=True),
            tok.encode("用Cursor打开DeepSeek和Qwen查一下WiFi方案", add_bos=True, add_eos=True),
            tok.encode_fim("北京", "酒店", "商旅", add_eos=True)[0],
        ]
        blocks: List[np.ndarray] = []
        for idx in range(16):
            seq = list(utts[idx % len(utts)]) + list(utts[(idx + 1) % len(utts)])
            seq = (seq + [PAD_ID] * 64)[:64]
            assert seq[0] == BOS_ID
            blocks.append(np.asarray(seq, dtype=np.uint16))
        np.concatenate(blocks[:12]).tofile(train_bin)
        np.concatenate(blocks[12:]).tofile(val_bin)

        s1_dir = tmp / "stage1"
        r_part1 = train_memmap_loop(
            cfg=cfg, tokenizer=tok, train_bin=train_bin, val_bin=val_bin, out_dir=s1_dir,
            steps=3, batch_size=4, grad_accum=2, lr=3e-3, warmup_steps=1,
            eval_every=3, save_every=2, log_every=3, val_blocks=8,
            device_str="cpu", resume_auto=True,
        )
        assert (s1_dir / "latest.pt").is_file() and (s1_dir / "best.pt").is_file()

        # Simulate Colab disconnect & resume from step 3 -> 6
        r_part2 = train_memmap_loop(
            cfg=cfg, tokenizer=tok, train_bin=train_bin, val_bin=val_bin, out_dir=s1_dir,
            steps=6, batch_size=4, grad_accum=2, lr=3e-3, warmup_steps=1,
            eval_every=3, save_every=3, log_every=3, val_blocks=8,
            device_str="cpu", resume_auto=True,
        )
        assert r_part2["final_loss"] < r_part1["initial_loss"]

        # Simulate idempotent re-run after completion (must skip training cleanly & produce valid JSON)
        r_done = train_memmap_loop(
            cfg=cfg, tokenizer=tok, train_bin=train_bin, val_bin=val_bin, out_dir=s1_dir,
            steps=6, batch_size=4, grad_accum=2, lr=3e-3, warmup_steps=1,
            eval_every=3, save_every=3, log_every=3, val_blocks=8,
            device_str="cpu", resume_auto=True,
        )
        json.dumps(r_done, allow_nan=False)

        # Simulate Stage 2 init from Stage 1 best + automatic dual I8/Q4_0 export
        s2_dir = tmp / "stage2"
        exp_dir = tmp / "exports"
        r_s2 = train_memmap_loop(
            cfg=cfg, tokenizer=tok, train_bin=train_bin, val_bin=val_bin, out_dir=s2_dir,
            steps=3, batch_size=4, grad_accum=1, lr=1e-3, warmup_steps=1,
            eval_every=3, save_every=3, log_every=3, val_blocks=8,
            device_str="cpu", init_from_ckpt=s1_dir / "best.pt",
            export_dir=exp_dir, export_prefix="tiny_test", export_quants=("I8", "Q4_0"),
        )
        assert (exp_dir / "tiny_test_i8.safetensors").is_file()
        assert (exp_dir / "tiny_test_q4.safetensors").is_file()
        print(
            f"  [PASS] Memmap + auto-resume (3->6->idempotent) + Stage1->2 + I8/Q4_0 export OK: "
            f"val_ce={r_s2['best_val_ce']:.4f}"
        )
    print("[self-test] distill_train.py SELF-TEST PASSED!")


def main(argv: Optional[Sequence[str]] = None) -> int:
    p = argparse.ArgumentParser(description="TypeNeo-LM v3 Pretrainer & Distillation Trainer")
    p.add_argument("--self-test", action="store_true")
    p.add_argument("--preset", choices=tuple(PRESET_CONFIGS.keys()), default="v3-small-30m")

    # High-throughput memmap mode (recommended for Colab L4/A100)
    p.add_argument("--train-bin", type=Path, default=None, help="Packed uint16 training shard (.bin)")
    p.add_argument("--val-bin", type=Path, default=None, help="Packed uint16 validation shard (.bin)")
    p.add_argument("--epochs", type=float, default=1.0, help="Auto-compute steps from epochs when --steps=0")
    p.add_argument("--grad-accum", type=int, default=None)
    p.add_argument("--gpu-profile", choices=("auto", "l4", "a100", "t4", "cpu"), default="auto")
    p.add_argument("--no-compile", action="store_true")
    p.add_argument("--resume-auto", action="store_true", help="Auto-resume from out_dir/latest.pt if present")
    p.add_argument("--init-from-ckpt", type=Path, default=None, help="Initialize Stage 2 weights from Stage 1 ckpt")
    p.add_argument("--eval-every", type=int, default=250)
    p.add_argument("--save-every", type=int, default=1000)
    p.add_argument("--log-every", type=int, default=25)
    p.add_argument("--val-blocks", type=int, default=3072)
    p.add_argument("--num-workers", type=int, default=2)
    p.add_argument("--export-dir", type=Path, default=None, help="Auto-export safetensors after training")
    p.add_argument("--export-prefix", type=str, default="typeneo_v3_small")
    p.add_argument("--export-quants", nargs="*", choices=("I8", "Q4_0"), default=[])

    # Legacy JSONL + replay KD mode
    p.add_argument("--train-jsonl", nargs="*", type=Path, default=[])
    p.add_argument("--replay-jsonl", nargs="*", type=Path, default=[])
    p.add_argument("--replay-oversample", type=float, default=3.5)

    # Shared options
    p.add_argument("--tokenizer", type=Path, default=None, help="Existing tokenizer.json (or build 16k from repo)")
    p.add_argument("--out-dir", type=Path, default=None)
    p.add_argument("--steps", type=int, default=0)
    p.add_argument("--batch-size", type=int, default=None)
    p.add_argument("--lr", type=float, default=6e-4)
    p.add_argument("--min-lr-ratio", type=float, default=0.1)
    p.add_argument("--warmup-steps", type=int, default=500)
    p.add_argument("--fim-prob", type=float, default=0.20)
    p.add_argument("--kd-alpha", type=float, default=0.50)
    p.add_argument("--kd-temp", type=float, default=1.5)
    p.add_argument("--aux-next2-weight", type=float, default=0.15)
    p.add_argument("--grad-checkpointing", action="store_true")
    p.add_argument("--device", type=str, default="auto")
    p.add_argument("--seed", type=int, default=42)
    args = p.parse_args(argv)

    if args.self_test:
        run_self_test()
        return 0

    if not args.out_dir or (not args.train_bin and not args.train_jsonl):
        p.error("Provide --out-dir and either --train-bin or --train-jsonl (or --self-test)")

    cfg = TypeNeoV3Config(**PRESET_CONFIGS[args.preset].to_dict())
    tok = HybridImeTokenizer.load(args.tokenizer) if args.tokenizer else build_hybrid_vocab_from_repo(cfg.vocab_size)

    if args.train_bin is not None:
        res = train_memmap_loop(
            cfg=cfg,
            tokenizer=tok,
            train_bin=args.train_bin,
            val_bin=args.val_bin,
            out_dir=args.out_dir,
            steps=args.steps,
            epochs=args.epochs,
            batch_size=args.batch_size,
            grad_accum=args.grad_accum,
            lr=args.lr,
            min_lr_ratio=args.min_lr_ratio,
            warmup_steps=args.warmup_steps,
            aux_next2_weight=args.aux_next2_weight,
            grad_checkpointing=args.grad_checkpointing,
            gpu_profile=args.gpu_profile,
            no_compile=args.no_compile,
            device_str=args.device,
            resume_auto=args.resume_auto,
            init_from_ckpt=args.init_from_ckpt,
            eval_every=args.eval_every,
            save_every=args.save_every,
            log_every=args.log_every,
            val_blocks=args.val_blocks,
            num_workers=args.num_workers,
            export_dir=args.export_dir,
            export_prefix=args.export_prefix,
            export_quants=args.export_quants,
            seed=args.seed,
        )
        print(json.dumps(res, indent=2, ensure_ascii=False))
        return 0

    samples, src_counts = load_training_samples(args.train_jsonl, args.replay_jsonl, replay_oversample=args.replay_oversample)
    print(f"Loaded {len(samples)} samples: {src_counts}")
    res = train_loop(
        cfg=cfg,
        tokenizer=tok,
        samples=samples,
        out_dir=args.out_dir,
        steps=args.steps if args.steps > 0 else 10000,
        batch_size=args.batch_size or 32,
        lr=args.lr,
        warmup_steps=args.warmup_steps,
        fim_prob=args.fim_prob,
        kd_alpha=args.kd_alpha,
        kd_temp=args.kd_temp,
        aux_next2_weight=args.aux_next2_weight,
        grad_checkpointing=args.grad_checkpointing,
        device_str=args.device,
        seed=args.seed,
    )
    print(json.dumps(res, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
