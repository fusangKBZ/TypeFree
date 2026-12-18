"""Commercial 7-Axis IME Evaluation Metrics & Side-by-Side P6.5 vs Engine v2 A/B Delta Reporter."""

from __future__ import annotations

from collections import defaultdict
from dataclasses import asdict, dataclass
import math
from typing import Dict, List, Optional, Sequence, Tuple

from .schema import ALL_AXES, AXIS_MULTI_TURN_REPLAY, EvalCase, EvalPrediction


def percentile(values: Sequence[float], q: float) -> float:
    """Compute exact linear-interpolated percentile q in [0.0, 1.0]."""
    if not values:
        return 0.0
    s = sorted(values)
    if len(s) == 1:
        return float(s[0])
    idx = q * (len(s) - 1)
    lo = int(math.floor(idx))
    hi = min(len(s) - 1, lo + 1)
    frac = idx - lo
    return float(s[lo] * (1.0 - frac) + s[hi] * frac)


def _rank_of(candidates: Sequence[str], gold: str) -> Optional[int]:
    """1-based rank of exact `gold` in candidates, or None if absent."""
    try:
        return list(candidates).index(gold) + 1
    except ValueError:
        return None


def _selection_keystrokes(rank: Optional[int], first_screen_size: int, gold_len: int) -> int:
    """Estimate user selection keystrokes for KSPC calculation.

    - rank == 1 (slot 0): 1 keystroke (Space)
    - 2 <= rank <= first_screen_size: 1 tap on first screen
    - rank > first_screen_size: 1 tap per page turn + 1 candidate tap
    - miss (rank is None): penalty = 2 * gold_len + 3 (retype / char-by-char fallback)
    """
    if rank is None:
        return 2 * max(1, gold_len) + 3
    if rank == 1:
        return 1
    if rank <= first_screen_size:
        return 1
    page_size = max(1, first_screen_size)
    pages = (rank - 1) // page_size
    return pages + 1


@dataclass
class AxisMetrics:
    axis: str
    count: int
    first_frame_top1: float
    final_top1: float
    top5: float
    first_screen_recall: float
    kspc: float
    candidate_jump_rate: float
    space_wysiwyg_mismatch_rate: float
    latency_p50_ms: float
    latency_p95_ms: float
    latency_p99_ms: float
    latency_mean_ms: float
    multi_turn_repeat_top1: Optional[float] = None

    def to_dict(self) -> Dict[str, object]:
        return asdict(self)


@dataclass
class EvalReport:
    engine_id: str
    scheme: str
    total_cases: int
    overall: AxisMetrics
    per_axis: Dict[str, AxisMetrics]

    def to_dict(self) -> Dict[str, object]:
        return {
            "engine_id": self.engine_id,
            "scheme": self.scheme,
            "total_cases": self.total_cases,
            "overall": self.overall.to_dict(),
            "per_axis": {k: v.to_dict() for k, v in self.per_axis.items()},
        }


def _aggregate_bucket(
    axis_name: str,
    pairs: Sequence[Tuple[EvalCase, EvalPrediction]],
) -> AxisMetrics:
    n = len(pairs)
    if n == 0:
        return AxisMetrics(
            axis=axis_name,
            count=0,
            first_frame_top1=0.0,
            final_top1=0.0,
            top5=0.0,
            first_screen_recall=0.0,
            kspc=0.0,
            candidate_jump_rate=0.0,
            space_wysiwyg_mismatch_rate=0.0,
            latency_p50_ms=0.0,
            latency_p95_ms=0.0,
            latency_p99_ms=0.0,
            latency_mean_ms=0.0,
            multi_turn_repeat_top1=None,
        )

    ff_top1 = 0
    fin_top1 = 0
    top5_hits = 0
    fs_hits = 0
    jumps = 0
    wysiwyg_mismatches = 0
    total_keystrokes = 0
    total_chars = 0
    latencies: List[float] = []
    repeat_total = 0
    repeat_top1 = 0

    for case, pred in pairs:
        gold = case.gold
        ff_cands = pred.first_frame_candidates
        fin_cands = pred.final_candidates
        ff0 = ff_cands[0] if ff_cands else ""
        fin0 = fin_cands[0] if fin_cands else ""

        if ff0 == gold:
            ff_top1 += 1
        rank = _rank_of(fin_cands, gold)
        if rank == 1:
            fin_top1 += 1
        if rank is not None and rank <= 5:
            top5_hits += 1
        if rank is not None and rank <= max(1, pred.first_screen_size):
            fs_hits += 1

        if ff0 != fin0:
            jumps += 1

        vis0 = pred.visible_slot0_at_space if pred.visible_slot0_at_space else ff0
        comm = pred.space_committed_text if pred.space_committed_text else fin0
        if vis0 != comm:
            wysiwyg_mismatches += 1

        raw_code = case.noisy_code_14 if (pred.scheme == "flypy14" and case.noisy_code_14) else (
            case.code_14 if pred.scheme == "flypy14" else case.code_26
        )
        total_keystrokes += len(raw_code) + _selection_keystrokes(rank, pred.first_screen_size, len(gold))
        total_chars += max(1, len(gold))

        if pred.keystroke_latencies_ms:
            latencies.extend(pred.keystroke_latencies_ms)
        else:
            latencies.append(pred.final_latency_ms)

        if case.is_repeat_entity and not case.is_undo_turn:
            repeat_total += 1
            if rank == 1:
                repeat_top1 += 1

    return AxisMetrics(
        axis=axis_name,
        count=n,
        first_frame_top1=ff_top1 / n,
        final_top1=fin_top1 / n,
        top5=top5_hits / n,
        first_screen_recall=fs_hits / n,
        kspc=total_keystrokes / max(1, total_chars),
        candidate_jump_rate=jumps / n,
        space_wysiwyg_mismatch_rate=wysiwyg_mismatches / n,
        latency_p50_ms=percentile(latencies, 0.50),
        latency_p95_ms=percentile(latencies, 0.95),
        latency_p99_ms=percentile(latencies, 0.99),
        latency_mean_ms=(sum(latencies) / len(latencies)) if latencies else 0.0,
        multi_turn_repeat_top1=(repeat_top1 / repeat_total) if repeat_total > 0 else None,
    )


def compute_report(
    cases: Sequence[EvalCase],
    predictions: Sequence[EvalPrediction],
    engine_id: Optional[str] = None,
    scheme: Optional[str] = None,
) -> EvalReport:
    """Join EvalCase corpus with EvalPredictions and compute full 7-axis commercial metrics."""
    pred_map: Dict[str, EvalPrediction] = {p.case_id: p for p in predictions}
    paired: List[Tuple[EvalCase, EvalPrediction]] = []
    missing: List[str] = []
    for c in cases:
        p = pred_map.get(c.case_id)
        if p is None:
            missing.append(c.case_id)
        else:
            paired.append((c, p))
    if missing:
        raise ValueError(f"Missing {len(missing)} predictions (first 5: {missing[:5]})")

    eff_engine = engine_id or (predictions[0].engine_id if predictions else "unknown")
    eff_scheme = scheme or (predictions[0].scheme if predictions else "flypy14")

    by_axis: Dict[str, List[Tuple[EvalCase, EvalPrediction]]] = defaultdict(list)
    for pair in paired:
        by_axis[pair[0].axis].append(pair)

    per_axis: Dict[str, AxisMetrics] = {}
    for ax in ALL_AXES:
        if ax in by_axis:
            per_axis[ax] = _aggregate_bucket(ax, by_axis[ax])
    for ax in sorted(by_axis):
        if ax not in per_axis:
            per_axis[ax] = _aggregate_bucket(ax, by_axis[ax])

    overall = _aggregate_bucket("overall", paired)
    return EvalReport(
        engine_id=eff_engine,
        scheme=eff_scheme,
        total_cases=len(paired),
        overall=overall,
        per_axis=per_axis,
    )


def _metric_delta(base: AxisMetrics, cand: AxisMetrics) -> Dict[str, object]:
    d: Dict[str, object] = {
        "axis": cand.axis,
        "count": cand.count,
        "first_frame_top1_delta": cand.first_frame_top1 - base.first_frame_top1,
        "final_top1_delta": cand.final_top1 - base.final_top1,
        "top5_delta": cand.top5 - base.top5,
        "first_screen_recall_delta": cand.first_screen_recall - base.first_screen_recall,
        "kspc_delta": cand.kspc - base.kspc,
        "candidate_jump_rate_delta": cand.candidate_jump_rate - base.candidate_jump_rate,
        "space_wysiwyg_mismatch_rate_delta": cand.space_wysiwyg_mismatch_rate - base.space_wysiwyg_mismatch_rate,
        "latency_p50_ms_delta": cand.latency_p50_ms - base.latency_p50_ms,
        "latency_p95_ms_delta": cand.latency_p95_ms - base.latency_p95_ms,
        "latency_p99_ms_delta": cand.latency_p99_ms - base.latency_p99_ms,
    }
    if base.multi_turn_repeat_top1 is not None and cand.multi_turn_repeat_top1 is not None:
        d["multi_turn_repeat_top1_delta"] = cand.multi_turn_repeat_top1 - base.multi_turn_repeat_top1
    return d


def compare_reports(
    cases: Sequence[EvalCase],
    baseline_preds: Sequence[EvalPrediction],
    candidate_preds: Sequence[EvalPrediction],
    baseline_name: str = "P6.5",
    candidate_name: str = "Engine v2",
) -> Dict[str, object]:
    """Produce a structured side-by-side P6.5 vs Engine v2 A/B delta report."""
    base_rep = compute_report(cases, baseline_preds, engine_id=baseline_name)
    cand_rep = compute_report(cases, candidate_preds, engine_id=candidate_name)

    base_map = {p.case_id: p for p in baseline_preds}
    cand_map = {p.case_id: p for p in candidate_preds}

    wins: List[Dict[str, str]] = []
    regressions: List[Dict[str, str]] = []
    for c in cases:
        bp = base_map[c.case_id]
        cp = cand_map[c.case_id]
        b_hit = bool(bp.final_candidates and bp.final_candidates[0] == c.gold)
        c_hit = bool(cp.final_candidates and cp.final_candidates[0] == c.gold)
        if c_hit and not b_hit:
            wins.append(
                {
                    "case_id": c.case_id,
                    "axis": c.axis,
                    "gold": c.gold,
                    "baseline_top1": bp.final_candidates[0] if bp.final_candidates else "",
                    "candidate_top1": cp.final_candidates[0] if cp.final_candidates else "",
                }
            )
        elif b_hit and not c_hit:
            regressions.append(
                {
                    "case_id": c.case_id,
                    "axis": c.axis,
                    "gold": c.gold,
                    "baseline_top1": bp.final_candidates[0] if bp.final_candidates else "",
                    "candidate_top1": cp.final_candidates[0] if cp.final_candidates else "",
                }
            )

    per_axis_deltas = {}
    for ax in ALL_AXES:
        if ax in base_rep.per_axis and ax in cand_rep.per_axis:
            per_axis_deltas[ax] = _metric_delta(base_rep.per_axis[ax], cand_rep.per_axis[ax])

    # Milestone gate checks on Engine v2 candidate
    ov = cand_rep.overall
    ax7 = cand_rep.per_axis.get(AXIS_MULTI_TURN_REPLAY)
    gates = {
        "jump_rate_lt_10pct": ov.candidate_jump_rate < 0.10,
        "wysiwyg_mismatch_lt_1pct": ov.space_wysiwyg_mismatch_rate < 0.01,
        "latency_p50_le_15ms": ov.latency_p50_ms <= 15.0,
        "multi_turn_repeat_ge_95pct": (
            ax7.multi_turn_repeat_top1 >= 0.95
            if (ax7 and ax7.multi_turn_repeat_top1 is not None)
            else None
        ),
    }

    return {
        "baseline": base_rep.to_dict(),
        "candidate": cand_rep.to_dict(),
        "overall_delta": _metric_delta(base_rep.overall, cand_rep.overall),
        "per_axis_delta": per_axis_deltas,
        "top1_wins": len(wins),
        "top1_regressions": len(regressions),
        "net_top1_gain": len(wins) - len(regressions),
        "sample_wins": wins[:15],
        "sample_regressions": regressions[:15],
        "milestone_gates": gates,
    }


def _pct(v: float) -> str:
    return f"{v * 100.0:.2f}%"


def _dpct(v: float) -> str:
    sign = "+" if v >= 0 else ""
    return f"{sign}{v * 100.0:.2f}pp"


def format_report_markdown(report: EvalReport) -> str:
    lines = [
        f"# TypeNeo Eval Suite v2 Report — `{report.engine_id}` (`{report.scheme}`, N={report.total_cases})",
        "",
        "| Axis | N | First-Frame Top-1 | Final Top-1 | Top-5 | First-Screen | KSPC | Jump Rate | WYSIWYG Mismatch | P50 / P95 / P99 (ms) |",
        "| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    rows = [report.overall] + [report.per_axis[ax] for ax in ALL_AXES if ax in report.per_axis]
    for m in rows:
        lines.append(
            f"| `{m.axis}` | {m.count} | {_pct(m.first_frame_top1)} | {_pct(m.final_top1)} | "
            f"{_pct(m.top5)} | {_pct(m.first_screen_recall)} | {m.kspc:.3f} | "
            f"{_pct(m.candidate_jump_rate)} | {_pct(m.space_wysiwyg_mismatch_rate)} | "
            f"{m.latency_p50_ms:.2f} / {m.latency_p95_ms:.2f} / {m.latency_p99_ms:.2f} |"
        )
    ax7 = report.per_axis.get(AXIS_MULTI_TURN_REPLAY)
    if ax7 and ax7.multi_turn_repeat_top1 is not None:
        lines.append("")
        lines.append(f"- **Axis 7 Repeat-Entity Turn-2+ Top-1**: `{_pct(ax7.multi_turn_repeat_top1)}`")
    return "\n".join(lines)


def format_ab_markdown(ab: Dict[str, object]) -> str:
    b = ab["baseline"]
    c = ab["candidate"]
    b_name = b["engine_id"]
    c_name = c["engine_id"]
    bo = b["overall"]
    co = c["overall"]
    do = ab["overall_delta"]

    lines = [
        f"# TypeNeo A/B Delta Report: `{b_name}` vs `{c_name}` (N={c['total_cases']}, scheme=`{c['scheme']}`)",
        "",
        "## Overall Headline Delta",
        "",
        f"| Metric | `{b_name}` | `{c_name}` | Delta (`{c_name} - {b_name}`) |",
        "| :--- | ---: | ---: | ---: |",
        f"| **First-Frame Top-1** | {_pct(bo['first_frame_top1'])} | {_pct(co['first_frame_top1'])} | **{_dpct(do['first_frame_top1_delta'])}** |",
        f"| **Final Top-1** | {_pct(bo['final_top1'])} | {_pct(co['final_top1'])} | **{_dpct(do['final_top1_delta'])}** |",
        f"| **Top-5** | {_pct(bo['top5'])} | {_pct(co['top5'])} | {_dpct(do['top5_delta'])} |",
        f"| **First-Screen Recall** | {_pct(bo['first_screen_recall'])} | {_pct(co['first_screen_recall'])} | {_dpct(do['first_screen_recall_delta'])} |",
        f"| **KSPC** (lower is better) | {bo['kspc']:.3f} | {co['kspc']:.3f} | {do['kspc_delta']:+.3f} |",
        f"| **Candidate Jump Rate** (lower is better) | {_pct(bo['candidate_jump_rate'])} | {_pct(co['candidate_jump_rate'])} | **{_dpct(do['candidate_jump_rate_delta'])}** |",
        f"| **Space WYSIWYG Mismatch** (lower is better) | {_pct(bo['space_wysiwyg_mismatch_rate'])} | {_pct(co['space_wysiwyg_mismatch_rate'])} | **{_dpct(do['space_wysiwyg_mismatch_rate_delta'])}** |",
        f"| **Latency P50 / P95 / P99 (ms)** | {bo['latency_p50_ms']:.2f} / {bo['latency_p95_ms']:.2f} / {bo['latency_p99_ms']:.2f} | {co['latency_p50_ms']:.2f} / {co['latency_p95_ms']:.2f} / {co['latency_p99_ms']:.2f} | {do['latency_p50_ms_delta']:+.2f} / {do['latency_p95_ms_delta']:+.2f} / {do['latency_p99_ms_delta']:+.2f} |",
        "",
        f"- **Top-1 Wins / Regressions / Net**: `+{ab['top1_wins']}` / `-{ab['top1_regressions']}` / **`{ab['net_top1_gain']:+d}`**",
        f"- **Milestone Gates (`{c_name}`)**: `{ab['milestone_gates']}`",
        "",
        "## Per-Axis Final Top-1 & Jump Rate Delta",
        "",
        f"| Axis | N | `{b_name}` Top-1 | `{c_name}` Top-1 | Delta Top-1 | `{b_name}` FF Top-1 | `{c_name}` FF Top-1 | Jump Delta |",
        "| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for ax in ALL_AXES:
        if ax not in ab["per_axis_delta"]:
            continue
        bm = b["per_axis"][ax]
        cm = c["per_axis"][ax]
        dm = ab["per_axis_delta"][ax]
        lines.append(
            f"| `{ax}` | {cm['count']} | {_pct(bm['final_top1'])} | {_pct(cm['final_top1'])} | "
            f"{_dpct(dm['final_top1_delta'])} | {_pct(bm['first_frame_top1'])} | {_pct(cm['first_frame_top1'])} | "
            f"{_dpct(dm['candidate_jump_rate_delta'])} |"
        )
    return "\n".join(lines)
