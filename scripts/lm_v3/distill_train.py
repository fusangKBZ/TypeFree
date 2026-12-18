#!/usr/bin/env python3
"""Failure-Driven Knowledge Distillation Trainer for TypeNeo-LM v3.

Supports:
  - Public CJK / chat / formal / tech / mixed-EN JSONL corpora (`{"text": "...", ...}`)
  - Optional precomputed Top-K teacher logits (`{"teacher_topk": [{"ids": [...], "logits": [...]}, ...]}`)
    from strong teachers (e.g. Qwen3-8B / Qwen3-14B) for sparse Top-K KL-div distillation
  - Failure-driven dynamic oversampling from `LocalReplayCollector` exported JSONL
    (`expectedText`/`gold`, `precedingContext`, `axisHint`/`reason`)
  - 20% Fill-in-the-Middle (FIM) bidirectional context objective (`<fim_pre>..<fim_suf>..<fim_mid>..`)
  - Lightweight Next-2 lookahead auxiliary head loss (`aux_next2`)
  - Cosine LR schedule with linear warmup, AdamW, grad clipping, BF16/FP16 AMP, and
    gradient checkpointing for single-GPU 24GB / 80GB training.

Usage:
  python -B scripts/lm_v3/distill_train.py --self-test
  python -B scripts/lm_v3/distill_train.py --preset v3-small-30m --train-jsonl data.jsonl \\
      --replay-jsonl replay.jsonl --out-dir runs/v3_small --steps 50000 --grad-checkpointing
"""

from __future__ import annotations

import argparse
from collections import Counter
import json
import math
from pathlib import Path
import random
import sys
import tempfile
from typing import Dict, List, Optional, Sequence, Tuple

import torch
import torch.nn.functional as F
from torch.utils.data import DataLoader, Dataset, WeightedRandomSampler

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from lm_v3.model import PRESET_CONFIGS, TypeNeoLMv3, TypeNeoV3Config
    from lm_v3.tokenizer import (
        HybridImeTokenizer,
        PAD_ID,
        build_hybrid_vocab_from_repo,
        build_tiny_test_tokenizer,
    )
else:
    from .model import PRESET_CONFIGS, TypeNeoLMv3, TypeNeoV3Config
    from .tokenizer import (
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
    """Load general JSONL corpora + LocalReplayCollector failure JSONLs with dynamic weights."""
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
            text = str(row.get("text", "")).strip()
            if len(text) < 2:
                continue
            domain = str(row.get("domain", "general"))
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
            # Compatible with LocalReplayCollector schema & eval_suite_v2 schema
            pre = str(row.get("precedingContext", row.get("prefix_context", ""))).strip()
            exp = str(row.get("expectedText", row.get("gold", ""))).strip()
            suf = str(row.get("afterContext", row.get("suffix_context", ""))).strip()
            text = (pre + exp + suf).strip()
            if len(text) < 2:
                continue
            reason = str(row.get("reason", row.get("axisHint", row.get("subtag", "default_replay")))).lower()
            mult = FAILURE_REASON_WEIGHTS.get(reason, FAILURE_REASON_WEIGHTS["default_replay"])
            eff_wt = max(1.0, replay_oversample * (mult / 2.5))
            samples.append(DistillSample(text=text, weight=eff_wt, source=f"replay:{reason}"))
            source_counts[f"replay:{reason}"] += 1

    return samples, dict(source_counts)


class FimDistillDataset(Dataset):
    """Tokenizes samples on the fly, applying FIM to `fim_prob` fraction of sequences."""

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
            # Split into prefix, middle (2..len//2), suffix for bidirectional after-cursor training
            n = len(text)
            mid_len = self.rng.randint(2, max(2, min(12, n // 2)))
            start = self.rng.randint(1, max(1, n - mid_len - 1))
            pre = text[:start]
            mid = text[start : start + mid_len]
            suf = text[start + mid_len :]
            ids, _ = self.tok.encode_fim(pre, suf, mid)
        else:
            ids = self.tok.encode(text, add_bos=True)

        ids = ids[: self.max_seq_len]
        if len(ids) < 3:
            ids = [self.tok.bos_id, self.tok.unk_id, self.tok.eos_id]
        return {
            "ids": ids,
            "teacher_topk": s.teacher_topk,
        }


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

    return {
        "input_ids": input_ids,
        "loss_mask": loss_mask,
        "teacher_topk": teacher_list,
    }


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
    """Compute combined CE + sparse Top-K teacher KL-div + Next-2 auxiliary lookahead loss."""
    B, T, V = logits.shape
    # Standard next-token CE: predict input_ids[:, 1:] from logits[:, :-1]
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

    # Sparse Top-K teacher KL divergence (when precomputed teacher logits are provided)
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

    # Next-2 auxiliary lookahead head loss: predict input_ids[:, 2:] from aux_logits[:, :-2]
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
    torch.manual_seed(seed)
    random.seed(seed)

    if device_str == "auto":
        device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    else:
        device = torch.device(device_str)

    cfg.vocab_size = tokenizer.vocab_size
    model = TypeNeoLMv3(cfg).to(device)
    model.grad_checkpointing = grad_checkpointing

    # Weight decay exclusion for RMSNorm parameters
    decay_params = [p for n, p in model.named_parameters() if p.requires_grad and p.ndim >= 2]
    no_decay_params = [p for n, p in model.named_parameters() if p.requires_grad and p.ndim < 2]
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
    torch.save(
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


def run_self_test() -> None:
    print("[self-test] Running TypeNeo-LM v3 distillation trainer self-test...")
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
        corpus_p = tmp / "corpus.jsonl"
        replay_p = tmp / "replay.jsonl"
        # Include teacher_topk logits on one sample to exercise sparse KD path!
        sample_ids = tok.encode("推荐您去北京商旅酒店", add_bos=True)
        topk_rows = [{"ids": [sample_ids[min(i + 1, len(sample_ids) - 1)], 10, 11], "logits": [4.0, 0.5, -0.5]} for i in range(len(sample_ids) - 1)]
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
        res = train_loop(
            cfg=cfg,
            tokenizer=tok,
            samples=samples,
            out_dir=tmp / "run",
            steps=6,
            batch_size=4,
            lr=3e-3,
            warmup_steps=2,
            fim_prob=0.25,
            kd_alpha=0.5,
            aux_next2_weight=0.15,
            grad_checkpointing=True,
            device_str="cpu",
        )
        assert math.isfinite(res["final_loss"]) and Path(res["checkpoint"]).is_file()
        assert res["final_loss"] < res["initial_loss"], f"Expected loss drop: {res}"
        print(
            f"  [PASS] 6-step CPU distillation + FIM + replay oversampling + grad_ckpt OK: "
            f"loss {res['initial_loss']:.3f} -> {res['final_loss']:.3f}"
        )
    print("[self-test] distill_train.py SELF-TEST PASSED!")


def main(argv: Optional[Sequence[str]] = None) -> int:
    p = argparse.ArgumentParser(description="TypeNeo-LM v3 Failure-Driven Distillation Trainer")
    p.add_argument("--self-test", action="store_true")
    p.add_argument("--preset", choices=tuple(PRESET_CONFIGS.keys()), default="v3-small-30m")
    p.add_argument("--train-jsonl", nargs="*", type=Path, default=[])
    p.add_argument("--replay-jsonl", nargs="*", type=Path, default=[])
    p.add_argument("--replay-oversample", type=float, default=3.5)
    p.add_argument("--tokenizer", type=Path, default=None, help="Existing tokenizer.json (or build 16k from repo)")
    p.add_argument("--out-dir", type=Path, default=None)
    p.add_argument("--steps", type=int, default=10000)
    p.add_argument("--batch-size", type=int, default=32)
    p.add_argument("--lr", type=float, default=3e-4)
    p.add_argument("--warmup-steps", type=int, default=500)
    p.add_argument("--fim-prob", type=float, default=0.20)
    p.add_argument("--kd-alpha", type=float, default=0.50)
    p.add_argument("--kd-temp", type=float, default=1.5)
    p.add_argument("--aux-next2-weight", type=float, default=0.15)
    p.add_argument("--grad-checkpointing", action="store_true")
    p.add_argument("--device", type=str, default="auto")
    args = p.parse_args(argv)

    if args.self_test:
        run_self_test()
        return 0

    if not args.train_jsonl or not args.out_dir:
        p.error("Provide --train-jsonl and --out-dir (or --self-test)")

    cfg = TypeNeoV3Config(**PRESET_CONFIGS[args.preset].to_dict())
    tok = HybridImeTokenizer.load(args.tokenizer) if args.tokenizer else build_hybrid_vocab_from_repo(cfg.vocab_size)
    samples, src_counts = load_training_samples(args.train_jsonl, args.replay_jsonl, replay_oversample=args.replay_oversample)
    print(f"Loaded {len(samples)} samples: {src_counts}")
    res = train_loop(
        cfg=cfg,
        tokenizer=tok,
        samples=samples,
        out_dir=args.out_dir,
        steps=args.steps,
        batch_size=args.batch_size,
        lr=args.lr,
        warmup_steps=args.warmup_steps,
        fim_prob=args.fim_prob,
        kd_alpha=args.kd_alpha,
        kd_temp=args.kd_temp,
        aux_next2_weight=args.aux_next2_weight,
        grad_checkpointing=args.grad_checkpointing,
        device_str=args.device,
    )
    print(json.dumps(res, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
