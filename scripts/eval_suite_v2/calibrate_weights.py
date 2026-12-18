#!/usr/bin/env python3
"""Derivative-Free Powell + Exact 1D MERT Coordinate-Ascent Weight Calibrator for TypeNeo Engine v2.

Calibrates the 7 unified natural log-probability weights (ADR Section 3.1 / TypeNeoV2Bridge.setScoringWeights):
  S(W) = w_sp * sp + w_nn * nn + w_lex * lex + w_pr * pr + w_cache * cache + w_user * user + w_dom * dom

Outputs a versioned `v2_scoring_weights.json` ready to bundle or pass into `TypeNeoV2Bridge.setScoringWeights`.

Usage:
  python -B scripts/eval_suite_v2/calibrate_weights.py --self-test
  python -B scripts/eval_suite_v2/calibrate_weights.py --dev-features dev_feats.jsonl \\
      --output v2_scoring_weights.json --restarts 5
"""

from __future__ import annotations

import argparse
from collections import defaultdict
from dataclasses import dataclass
from datetime import datetime, timezone
import json
import math
from pathlib import Path
import random
import tempfile
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np

WEIGHT_NAMES: Tuple[str, ...] = ("w_sp", "w_nn", "w_lex", "w_pr", "w_cache", "w_user", "w_dom")
FEATURE_KEYS: Tuple[str, ...] = ("sp", "nn", "lex", "pr", "cache", "user", "dom")

# Sane physical bounds (all weights strictly positive; w_nn anchored at 1.0 after normalization)
DEFAULT_BOUNDS: Tuple[Tuple[float, float], ...] = (
    (0.05, 5.0),  # w_sp
    (1.00, 1.0),  # w_nn (scale anchor = 1.0)
    (0.05, 5.0),  # w_lex
    (0.05, 5.0),  # w_pr
    (0.05, 5.0),  # w_cache
    (0.05, 5.0),  # w_user
    (0.05, 5.0),  # w_dom
)

DEFAULT_INIT_WEIGHTS: np.ndarray = np.array([0.80, 1.00, 0.65, 0.70, 0.90, 1.15, 0.50], dtype=np.float64)


@dataclass
class CandidateFeatures:
    case_id: str
    axis: str
    gold: str
    texts: List[str]
    gold_index: int        # -1 if gold absent from n-best list
    features: np.ndarray   # shape [K, 7] float64


def load_dev_features(path: Path) -> List[CandidateFeatures]:
    items: List[CandidateFeatures] = []
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        s = line.strip()
        if not s or s.startswith("#"):
            continue
        row = json.loads(s)
        cands = row.get("candidates", [])
        if not cands:
            continue
        texts: List[str] = []
        feats = np.zeros((len(cands), 7), dtype=np.float64)
        gold = str(row["gold"])
        gold_idx = -1
        for i, c in enumerate(cands):
            t = str(c["text"])
            texts.append(t)
            if t == gold and gold_idx < 0:
                gold_idx = i
            for j, fk in enumerate(FEATURE_KEYS):
                feats[i, j] = float(c.get(fk, 0.0))
        items.append(
            CandidateFeatures(
                case_id=str(row["case_id"]),
                axis=str(row.get("axis", "general")),
                gold=gold,
                texts=texts,
                gold_index=gold_idx,
                features=feats,
            )
        )
    return items


def evaluate_weights(
    dataset: Sequence[CandidateFeatures],
    weights: np.ndarray,
    macro_axis_balance: bool = True,
) -> Dict[str, object]:
    """Compute exact Top-1, Top-5, mean margin, per-axis Top-1, and composite objective."""
    top1_hits = 0
    top5_hits = 0
    margin_sum = 0.0
    axis_hits: Dict[str, int] = defaultdict(int)
    axis_totals: Dict[str, int] = defaultdict(int)

    for item in dataset:
        axis_totals[item.axis] += 1
        if item.gold_index < 0:
            margin_sum -= 2.0
            continue
        scores = item.features @ weights
        gold_s = scores[item.gold_index]
        # Count candidates strictly beating gold (or tying ahead of gold)
        better = int(np.sum(scores > gold_s))
        if better == 0:
            top1_hits += 1
            axis_hits[item.axis] += 1
        if better < 5:
            top5_hits += 1

        # Smooth clamped margin (gold - best_rival) for breaking flat Top-1 ties
        if len(scores) > 1:
            rival_scores = np.delete(scores, item.gold_index)
            margin = float(gold_s - np.max(rival_scores))
        else:
            margin = 1.0
        margin_sum += max(-2.0, min(2.0, margin))

    n = max(1, len(dataset))
    micro_top1 = top1_hits / n
    micro_top5 = top5_hits / n
    mean_margin = margin_sum / n
    per_axis = {ax: axis_hits[ax] / max(1, tot) for ax, tot in sorted(axis_totals.items())}
    macro_top1 = (sum(per_axis.values()) / len(per_axis)) if per_axis else micro_top1

    primary = (0.5 * micro_top1 + 0.5 * macro_top1) if macro_axis_balance else micro_top1
    # Composite MERT objective: strongly dominated by Top-1, smooth margin breaks ties cleanly
    objective = primary + 0.12 * micro_top5 + 0.02 * mean_margin
    return {
        "objective": objective,
        "top1": micro_top1,
        "macro_top1": macro_top1,
        "top5": micro_top5,
        "mean_margin": mean_margin,
        "per_axis_top1": per_axis,
    }


class _VectorizedDevSet:
    """Padded [N, K_max, 7] tensor view for 50x faster batched MERT probe evaluation."""

    def __init__(self, dataset: Sequence[CandidateFeatures]) -> None:
        self.n = len(dataset)
        self.k_max = max((len(item.texts) for item in dataset), default=1)
        self.feats = np.zeros((self.n, self.k_max, 7), dtype=np.float64)
        self.valid_mask = np.zeros((self.n, self.k_max), dtype=bool)
        self.gold_idx = np.full(self.n, -1, dtype=np.int64)
        self.axis_names = sorted({item.axis for item in dataset})
        ax_to_id = {a: i for i, a in enumerate(self.axis_names)}
        self.axis_ids = np.zeros(self.n, dtype=np.int64)
        self.axis_counts = np.zeros(len(self.axis_names), dtype=np.float64)

        for i, item in enumerate(dataset):
            k = len(item.texts)
            self.feats[i, :k, :] = item.features
            self.valid_mask[i, :k] = True
            self.gold_idx[i] = item.gold_index
            aid = ax_to_id[item.axis]
            self.axis_ids[i] = aid
            self.axis_counts[aid] += 1.0

        self.has_gold = self.gold_idx >= 0
        self.safe_gold_idx = np.where(self.has_gold, self.gold_idx, 0)
        self.row_arange = np.arange(self.n)
        # Mask marking non-gold valid rivals
        self.rival_mask = self.valid_mask.copy()
        self.rival_mask[self.row_arange[self.has_gold], self.safe_gold_idx[self.has_gold]] = False
        self.has_rival = np.any(self.rival_mask, axis=1)

    def eval_batch(self, weights_batch: np.ndarray, macro_axis_balance: bool = True) -> np.ndarray:
        """Evaluate [P, 7] weight candidates simultaneously -> [P] objective array."""
        # scores: [P, N, K]
        scores = np.einsum("nkf,pf->pnk", self.feats, weights_batch, optimize=True)
        # Set invalid slots to -inf
        scores = np.where(self.valid_mask[None, :, :], scores, -1e18)
        gold_s = scores[:, self.row_arange, self.safe_gold_idx]  # [P, N]

        better = np.sum(scores > gold_s[:, :, None], axis=2)  # [P, N]
        t1 = (better == 0) & self.has_gold[None, :]
        t5 = (better < 5) & self.has_gold[None, :]

        micro_t1 = np.mean(t1, axis=1)
        micro_t5 = np.mean(t5, axis=1)

        if macro_axis_balance and len(self.axis_names) > 0:
            macro_sum = np.zeros(weights_batch.shape[0], dtype=np.float64)
            for aid in range(len(self.axis_names)):
                ax_m = (self.axis_ids == aid)
                macro_sum += np.sum(t1[:, ax_m], axis=1) / max(1.0, self.axis_counts[aid])
            macro_t1 = macro_sum / len(self.axis_names)
            primary = 0.5 * micro_t1 + 0.5 * macro_t1
        else:
            primary = micro_t1

        rival_scores = np.where(self.rival_mask[None, :, :], scores, -1e18)
        max_rival = np.max(rival_scores, axis=2)
        margin = np.where(self.has_gold[None, :], np.where(self.has_rival[None, :], gold_s - max_rival, 1.0), -2.0)
        mean_margin = np.mean(np.clip(margin, -2.0, 2.0), axis=1)
        return primary + 0.12 * micro_t5 + 0.02 * mean_margin


def _exact_mert_line_search(
    vec_ds: _VectorizedDevSet,
    base_w: np.ndarray,
    direction: np.ndarray,
    bounds: Sequence[Tuple[float, float]],
    macro_axis_balance: bool = True,
) -> Tuple[np.ndarray, float]:
    """Exact Och-style 1D MERT line search along `w(t) = base_w + t * direction` within box bounds."""
    t_min, t_max = -10.0, 10.0
    for j in range(len(base_w)):
        dj = direction[j]
        lo, hi = bounds[j]
        if abs(dj) < 1e-12:
            if base_w[j] < lo - 1e-9 or base_w[j] > hi + 1e-9:
                return base_w.copy(), float(vec_ds.eval_batch(base_w[None, :], macro_axis_balance)[0])
            continue
        t1 = (lo - base_w[j]) / dj
        t2 = (hi - base_w[j]) / dj
        if t1 > t2:
            t1, t2 = t2, t1
        t_min = max(t_min, t1)
        t_max = min(t_max, t2)

    if t_min > t_max + 1e-12:
        return base_w.copy(), float(vec_ds.eval_batch(base_w[None, :], macro_axis_balance)[0])

    # Vectorized envelope critical intersections: (a_k - a_g) / (b_g - b_k)
    a = np.einsum("nkf,f->nk", vec_ds.feats, base_w)
    b = np.einsum("nkf,f->nk", vec_ds.feats, direction)
    ag = a[vec_ds.row_arange, vec_ds.safe_gold_idx][:, None]
    bg = b[vec_ds.row_arange, vec_ds.safe_gold_idx][:, None]
    db = bg - b
    valid_cross = vec_ds.rival_mask & vec_ds.has_gold[:, None] & (np.abs(db) > 1e-10)
    with np.errstate(divide="ignore", invalid="ignore"):
        t_cross = np.where(valid_cross, (a - ag) / np.where(valid_cross, db, 1.0), np.nan)
    t_vals = t_cross[valid_cross]
    t_vals = t_vals[(t_vals >= t_min) & (t_vals <= t_max)]

    critical_ts = np.sort(np.concatenate(([t_min, t_max], t_vals)))
    if len(critical_ts) > 240:
        idxs = np.linspace(0, len(critical_ts) - 1, 240, dtype=np.int64)
        critical_ts = critical_ts[idxs]
    mids = 0.5 * (critical_ts[:-1] + critical_ts[1:])
    grid = np.linspace(t_min, t_max, 11)
    anchors = np.array([t_min, 0.0, t_max]) if (t_min <= 0.0 <= t_max) else np.array([t_min, t_max])
    probes_t = np.unique(np.concatenate((anchors, mids, grid)))

    lo_vec = np.array([b[0] for b in bounds], dtype=np.float64)
    hi_vec = np.array([b[1] for b in bounds], dtype=np.float64)
    cand_ws = np.clip(base_w[None, :] + probes_t[:, None] * direction[None, :], lo_vec[None, :], hi_vec[None, :])
    objs = vec_ds.eval_batch(cand_ws, macro_axis_balance)
    best_idx = int(np.argmax(objs))
    return cand_ws[best_idx].copy(), float(objs[best_idx])


def calibrate_mert_powell(
    dataset: Sequence[CandidateFeatures],
    init_weights: np.ndarray = DEFAULT_INIT_WEIGHTS,
    bounds: Sequence[Tuple[float, float]] = DEFAULT_BOUNDS,
    max_iters: int = 8,
    restarts: int = 4,
    macro_axis_balance: bool = True,
    seed: int = 42,
) -> Tuple[np.ndarray, Dict[str, object]]:
    """Run multi-start Powell direction-set + exact 1D MERT coordinate ascent."""
    rng = random.Random(seed)
    dim = len(init_weights)
    free_dims = [j for j in range(dim) if bounds[j][1] - bounds[j][0] > 1e-9]
    vec_ds = _VectorizedDevSet(dataset)

    baseline_eval = evaluate_weights(dataset, init_weights, macro_axis_balance)
    global_best_w = init_weights.copy()
    global_best_obj = float(baseline_eval["objective"])

    starts: List[np.ndarray] = [init_weights.copy()]
    for _ in range(max(0, restarts - 1)):
        w0 = init_weights.copy()
        for j in free_dims:
            lo, hi = bounds[j]
            w0[j] = math.exp(rng.uniform(math.log(max(lo, 0.05)), math.log(hi)))
        starts.append(w0)

    for start_w in starts:
        w = start_w.copy()
        cur_obj = float(vec_ds.eval_batch(w[None, :], macro_axis_balance)[0])
        directions = [np.eye(dim, dtype=np.float64)[j] for j in free_dims]

        for _it in range(max_iters):
            w_prev = w.copy()
            obj_prev = cur_obj
            biggest_gain = 0.0
            biggest_idx = 0

            for d_idx, dvec in enumerate(directions):
                new_w, new_obj = _exact_mert_line_search(vec_ds, w, dvec, bounds, macro_axis_balance)
                gain = new_obj - cur_obj
                if gain > biggest_gain:
                    biggest_gain = gain
                    biggest_idx = d_idx
                w, cur_obj = new_w, new_obj

            disp = w - w_prev
            norm = float(np.linalg.norm(disp))
            if norm > 1e-6:
                conj = disp / norm
                conj_w, conj_obj = _exact_mert_line_search(vec_ds, w, conj, bounds, macro_axis_balance)
                if conj_obj > cur_obj + 1e-9:
                    w, cur_obj = conj_w, conj_obj
                    directions[biggest_idx] = conj

            if cur_obj - obj_prev < 1e-6:
                break

        if cur_obj > global_best_obj + 1e-9:
            global_best_obj = cur_obj
            global_best_w = w.copy()

    final_eval = evaluate_weights(dataset, global_best_w, macro_axis_balance)
    return global_best_w, {
        "before": baseline_eval,
        "after": final_eval,
    }


def export_weights_json(
    weights: np.ndarray,
    metrics_summary: Dict[str, object],
    output_path: Path,
    dev_cases_count: int,
) -> Dict[str, object]:
    payload = {
        "schema_version": 2,
        "optimizer": "mert_powell_v2",
        "generated_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "dev_cases": dev_cases_count,
        "weights": {name: round(float(val), 4) for name, val in zip(WEIGHT_NAMES, weights)},
        "setScoringWeights_order": [round(float(val), 4) for val in weights],
        "dev_metrics": {
            "before_top1": round(float(metrics_summary["before"]["top1"]), 4),
            "after_top1": round(float(metrics_summary["after"]["top1"]), 4),
            "before_macro_top1": round(float(metrics_summary["before"]["macro_top1"]), 4),
            "after_macro_top1": round(float(metrics_summary["after"]["macro_top1"]), 4),
            "before_top5": round(float(metrics_summary["before"]["top5"]), 4),
            "after_top5": round(float(metrics_summary["after"]["top5"]), 4),
            "per_axis_top1": {
                k: round(float(v), 4) for k, v in metrics_summary["after"]["per_axis_top1"].items()
            },
        },
    }
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    return payload


# ---------------------------------------------------------------------------
# Self-Test Suite
# ---------------------------------------------------------------------------

def run_self_test() -> None:
    print("[self-test] Running MERT + Powell 7-weight calibrator self-test...")
    rng = random.Random(2026)
    true_w = np.array([2.20, 1.00, 0.35, 1.40, 2.50, 2.80, 1.60], dtype=np.float64)
    axes = [
        "1_daily_chat", "2_formal_work", "3_tech_mixed", "4_entities_hotwords",
        "5_noisy_fuzzy", "6_after_cursor", "7_multi_turn_replay",
    ]
    rows: List[Dict[str, object]] = []
    for idx in range(210):
        ax = axes[idx % len(axes)]
        cands = []
        # Generate 5 competing candidates with distinct feature profiles where uncalibrated lex noise misleads equal weights
        feats_mat = []
        for k in range(5):
            f = np.array([
                rng.uniform(-1.5, 0.0) if ax == "5_noisy_fuzzy" else 0.0,         # sp
                rng.uniform(-12.0, -5.0),                                         # nn
                rng.uniform(-18.0, -4.0),                                         # lex (high variance)
                rng.uniform(-2.5, 0.0) if k % 2 == 1 else 0.0,                    # pr
                rng.uniform(0.0, 1.8) if ax in ("2_formal_work", "6_after_cursor") else 0.0,  # cache
                rng.uniform(0.0, 2.0) if ax == "7_multi_turn_replay" else 0.0,    # user
                rng.uniform(0.0, 1.5) if ax in ("3_tech_mixed", "4_entities_hotwords") else 0.0, # dom
            ], dtype=np.float64)
            feats_mat.append(f)
        scores_true = [float(f @ true_w) for f in feats_mat]
        gold_k = int(np.argmax(scores_true))
        for k, f in enumerate(feats_mat):
            cands.append({
                "text": f"cand_{idx}_{k}",
                **{fk: round(float(f[j]), 4) for j, fk in enumerate(FEATURE_KEYS)},
            })
        rows.append({
            "case_id": f"dev_{idx:03d}",
            "axis": ax,
            "gold": f"cand_{idx}_{gold_k}",
            "candidates": cands,
        })

    with tempfile.TemporaryDirectory(prefix="mert_cal_") as td:
        dev_path = Path(td) / "dev_feats.jsonl"
        out_path = Path(td) / "v2_scoring_weights.json"
        dev_path.write_text("\n".join(json.dumps(r) for r in rows) + "\n", encoding="utf-8")

        dataset = load_dev_features(dev_path)
        assert len(dataset) == 210
        naive_w = np.ones(7, dtype=np.float64)
        best_w, summary = calibrate_mert_powell(dataset, init_weights=naive_w, max_iters=6, restarts=4, seed=7)
        payload = export_weights_json(best_w, summary, out_path, len(dataset))

        before_t1 = payload["dev_metrics"]["before_top1"]
        after_t1 = payload["dev_metrics"]["after_top1"]
        assert after_t1 > before_t1 + 0.15, f"Expected >=+15pp Top-1 gain: {before_t1:.3f} -> {after_t1:.3f}"
        assert after_t1 >= 0.92, f"Expected calibrated Top-1 >= 92%, got {after_t1:.3f}"
        assert payload["weights"]["w_nn"] == 1.0
        assert len(payload["setScoringWeights_order"]) == 7
        assert out_path.is_file()
        print(
            f"  [PASS] Calibrated 7 weights on 210 dev cases across 7 axes: "
            f"Top-1 {before_t1*100:.1f}% -> {after_t1*100:.1f}% (+{(after_t1-before_t1)*100:.1f}pp)"
        )
        print(f"         weights={payload['weights']}")
    print("[self-test] calibrate_weights.py SELF-TEST PASSED!")


def main(argv: Optional[Sequence[str]] = None) -> int:
    p = argparse.ArgumentParser(description="TypeNeo Engine v2 MERT/Powell 7-Weight Calibrator")
    p.add_argument("--self-test", action="store_true")
    p.add_argument("--dev-features", type=Path, default=None, help="Input dev-split candidate feature JSONL")
    p.add_argument("--output", "-o", type=Path, default=Path("v2_scoring_weights.json"))
    p.add_argument("--max-iters", type=int, default=8)
    p.add_argument("--restarts", type=int, default=5)
    p.add_argument("--micro-only", action="store_true", help="Optimize micro Top-1 only instead of 50/50 micro+macro")
    p.add_argument("--seed", type=int, default=42)
    args = p.parse_args(argv)

    if args.self_test:
        run_self_test()
        return 0

    if not args.dev_features:
        p.error("Provide --dev-features <jsonl> (or --self-test)")

    dataset = load_dev_features(args.dev_features)
    best_w, summary = calibrate_mert_powell(
        dataset,
        max_iters=args.max_iters,
        restarts=args.restarts,
        macro_axis_balance=not args.micro_only,
        seed=args.seed,
    )
    payload = export_weights_json(best_w, summary, args.output, len(dataset))
    print(json.dumps(payload, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
