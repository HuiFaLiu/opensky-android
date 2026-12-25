#!/usr/bin/env python3
"""Analyze SoraLog telemetry from paired interleaved Sora-RealEval-20 runs.

Supports both structured JSON payloads (`SoraLog: {"task_id": ...}`) and
key=value telemetry pairs (`task_id=... arm=A tier=B trial=1 success=true ...`).
Python 3 standard library only.
"""

from __future__ import annotations

import argparse
import json
import math
import random
import re
import sys
from pathlib import Path
from typing import Any

_KV_RE = re.compile(r"([A-Za-z_][A-Za-z0-9_]*)=(\"[^\"]*\"|'[^']*'|\S+)")
_CRITICAL_PATH_FIELDS = (
    "capture_ms",
    "encode_ms",
    "net_ms",
    "decode_ms",
    "action_ms",
    "settle_ms",
)


def _coerce_value(raw: str) -> Any:
    """Convert raw string telemetry token to bool/int/float when appropriate."""
    val = raw.strip()
    if len(val) >= 2 and val[0] == val[-1] and val[0] in ("'", '"'):
        return val[1:-1]
    lower = val.lower()
    if lower in ("true", "yes"):
        return True
    if lower in ("false", "no"):
        return False
    try:
        if "." in val or "e" in lower:
            return float(val)
        return int(val)
    except ValueError:
        return val


def _normalize_record(rec: dict[str, Any]) -> dict[str, Any]:
    """Normalize common field types in a parsed SoraLog record."""
    out = dict(rec)
    if "arm" in out and isinstance(out["arm"], str):
        out["arm"] = out["arm"].upper()
    if "tier" in out and isinstance(out["tier"], str):
        out["tier"] = out["tier"].upper()
    if "success" in out and not isinstance(out["success"], bool):
        if isinstance(out["success"], (int, float)):
            out["success"] = bool(out["success"])
        elif isinstance(out["success"], str):
            low = out["success"].strip().lower()
            out["success"] = low in ("true", "1", "yes", "pass", "ok")
    for field in ("e2e_ms", "wall_e2e_ms", "ptr", "otr", "rrr", "ror", *_CRITICAL_PATH_FIELDS):
        if field in out and isinstance(out[field], str):
            out[field] = _coerce_value(out[field])
    if "trial" in out and isinstance(out["trial"], str):
        coerced = _coerce_value(out["trial"])
        if isinstance(coerced, (int, float)):
            out["trial"] = int(coerced)
    return out


def parse_soralog_lines(lines: list[str]) -> list[dict]:
    """Parse `adb logcat -s SoraLog` lines into structured telemetry records.

    Accepts either:
    - JSON payloads containing at least `task_id` (e.g. `SoraLog: {"task_id": ...}`)
    - key=value pairs containing at least `task_id=...`
    """
    records: list[dict] = []
    for line in lines:
        stripped = line.strip()
        if not stripped or stripped.startswith("---------"):
            continue

        # Prefer extracting JSON object if present on the line.
        brace_idx = stripped.find("{")
        if brace_idx != -1:
            candidate = stripped[brace_idx:]
            end_idx = candidate.rfind("}")
            if end_idx != -1:
                try:
                    parsed = json.loads(candidate[: end_idx + 1])
                    if isinstance(parsed, dict) and "task_id" in parsed:
                        records.append(_normalize_record(parsed))
                        continue
                except json.JSONDecodeError:
                    pass

        # Fallback: parse key=value pairs after optional `SoraLog:` prefix.
        payload = stripped
        marker = re.search(r"\bSoraLog\s*:\s*", stripped)
        if marker:
            payload = stripped[marker.end() :]
        pairs = _KV_RE.findall(payload)
        if pairs:
            rec = {k: _coerce_value(v) for k, v in pairs}
            if "task_id" in rec:
                records.append(_normalize_record(rec))

    return records


def _percentile(values: list[float], pct: float) -> float:
    """Compute linear-interpolated percentile (0..100) for a non-empty list."""
    if not values:
        return 0.0
    sorted_vals = sorted(float(v) for v in values)
    if len(sorted_vals) == 1:
        return sorted_vals[0]
    rank = (pct / 100.0) * (len(sorted_vals) - 1)
    lo = math.floor(rank)
    hi = math.ceil(rank)
    if lo == hi:
        return sorted_vals[lo]
    weight = rank - lo
    return sorted_vals[lo] * (1.0 - weight) + sorted_vals[hi] * weight


def compute_paired_bootstrap_ci(
    deltas: list[float], n_resamples: int = 2000, seed: int = 42
) -> tuple[float, float, float]:
    """Return `(mean_delta, ci_low, ci_high)` via deterministic paired bootstrap.

    Returns `(0.0, 0.0, 0.0)` for an empty list.
    """
    if not deltas:
        return (0.0, 0.0, 0.0)
    vals = [float(x) for x in deltas]
    n = len(vals)
    mean_delta = sum(vals) / n
    if n == 1:
        return (mean_delta, mean_delta, mean_delta)

    rng = random.Random(seed)
    resamples: list[float] = []
    for _ in range(n_resamples):
        sample_sum = 0.0
        for _ in range(n):
            sample_sum += vals[rng.randrange(n)]
        resamples.append(sample_sum / n)

    resamples.sort()
    ci_low = _percentile(resamples, 2.5)
    ci_high = _percentile(resamples, 97.5)
    return (mean_delta, ci_low, ci_high)


def compute_mcnemar_pvalue(b: int, c: int) -> float:
    """Exact two-sided binomial McNemar p-value on discordant pairs `b` and `c`."""
    n = b + c
    if n == 0:
        return 1.0
    tail = sum(math.comb(n, k) for k in range(0, min(b, c) + 1)) / (2**n)
    return min(1.0, 2.0 * tail)


def compute_pass_at_k(trials_by_task: dict[str, list[bool]], k: int) -> float:
    """Fraction of tasks with >= k trials where all first k trials succeeded."""
    if k <= 0 or not trials_by_task:
        return 0.0
    qualifying = 0
    passed = 0
    for outcomes in trials_by_task.values():
        if len(outcomes) >= k:
            qualifying += 1
            if all(bool(x) for x in outcomes[:k]):
                passed += 1
    if qualifying == 0:
        return 0.0
    return passed / qualifying


def _wall_e2e(rec: dict[str, Any]) -> float | None:
    if "wall_e2e_ms" in rec and isinstance(rec["wall_e2e_ms"], (int, float)):
        return float(rec["wall_e2e_ms"])
    if "e2e_ms" in rec and isinstance(rec["e2e_ms"], (int, float)):
        return float(rec["e2e_ms"])
    return None


def _critical_path_ms(rec: dict[str, Any]) -> float | None:
    present = False
    total = 0.0
    for field in _CRITICAL_PATH_FIELDS:
        val = rec.get(field)
        if isinstance(val, (int, float)):
            present = True
            total += float(val)
    return total if present else None


def _mean_rate(records: list[dict[str, Any]], key: str) -> float:
    vals = [float(r[key]) for r in records if isinstance(r.get(key), (int, float, bool))]
    return (sum(vals) / len(vals)) if vals else 0.0


def _summarize_arm(arm_records: list[dict[str, Any]], k: int = 3) -> dict[str, Any]:
    wall_vals = [v for r in arm_records if (v := _wall_e2e(r)) is not None]
    crit_vals = [v for r in arm_records if (v := _critical_path_ms(r)) is not None]

    tier_a = [r for r in arm_records if str(r.get("tier", "")).upper() == "A"]
    tier_b = [r for r in arm_records if str(r.get("tier", "")).upper() == "B"]

    trials_by_task: dict[str, list[bool]] = {}
    for r in arm_records:
        tid = str(r.get("task_id", ""))
        if not tid:
            continue
        trials_by_task.setdefault(tid, []).append(bool(r.get("success", False)))

    # If records carry explicit `trial` numbers, sort outcomes by trial index per task.
    if arm_records and all("trial" in r for r in arm_records):
        grouped_indexed: dict[str, list[tuple[int, bool]]] = {}
        for r in arm_records:
            tid = str(r.get("task_id", ""))
            trial_num = int(r.get("trial", 0))
            grouped_indexed.setdefault(tid, []).append((trial_num, bool(r.get("success", False))))
        trials_by_task = {
            tid: [ok for _, ok in sorted(items, key=lambda pair: pair[0])]
            for tid, items in grouped_indexed.items()
        }

    return {
        "n_records": len(arm_records),
        "n_tasks": len(trials_by_task),
        "wall_e2e_p50_ms": _percentile(wall_vals, 50),
        "wall_e2e_p90_ms": _percentile(wall_vals, 90),
        "critical_path_p50_ms": _percentile(crit_vals, 50),
        "critical_path_p90_ms": _percentile(crit_vals, 90),
        "tier_a_sr": _mean_rate(tier_a, "success"),
        "tier_b_sr": _mean_rate(tier_b, "success"),
        "sr": _mean_rate(arm_records, "success"),
        "pass_at_k": compute_pass_at_k(trials_by_task, k),
        "ptr": _mean_rate(arm_records, "ptr"),
        "otr": _mean_rate(arm_records, "otr"),
        "rrr": _mean_rate(arm_records, "rrr"),
        "ror": _mean_rate(arm_records, "ror"),
    }


def summarize_experiment(records: list[dict], k: int = 3) -> dict:
    """Summarize paired A/B SoraLog telemetry records.

    Computes per-arm dual-metric E2E (wall vs non-overlapping critical path),
    separated Tier-A / Tier-B SR, overall SR, pass^k, PTR/OTR/RRR/ROR rates,
    paired latency delta bootstrap CI (B - A), and exact McNemar p-value.
    """
    arm_a = [r for r in records if str(r.get("arm", "A")).upper() == "A"]
    arm_b = [r for r in records if str(r.get("arm", "")).upper() == "B"]

    arms_summary = {
        "A": _summarize_arm(arm_a, k=k),
        "B": _summarize_arm(arm_b, k=k),
    }

    # Build paired comparisons across tasks present in both A and B.
    a_by_task: dict[str, list[dict[str, Any]]] = {}
    b_by_task: dict[str, list[dict[str, Any]]] = {}
    for r in arm_a:
        a_by_task.setdefault(str(r["task_id"]), []).append(r)
    for r in arm_b:
        b_by_task.setdefault(str(r["task_id"]), []).append(r)

    common_tasks = sorted(set(a_by_task.keys()) & set(b_by_task.keys()))
    deltas: list[float] = []
    b_wins = 0  # A failed, B succeeded
    c_wins = 0  # A succeeded, B failed

    for tid in common_tasks:
        a_recs = a_by_task[tid]
        b_recs = b_by_task[tid]

        a_e2e = [v for r in a_recs if (v := _wall_e2e(r)) is not None]
        b_e2e = [v for r in b_recs if (v := _wall_e2e(r)) is not None]
        if a_e2e and b_e2e:
            deltas.append((sum(b_e2e) / len(b_e2e)) - (sum(a_e2e) / len(a_e2e)))

        a_ok = _mean_rate(a_recs, "success") >= 0.5
        b_ok = _mean_rate(b_recs, "success") >= 0.5
        if (not a_ok) and b_ok:
            b_wins += 1
        elif a_ok and (not b_ok):
            c_wins += 1

    mean_delta, ci_low, ci_high = compute_paired_bootstrap_ci(deltas)
    mcnemar_p = compute_mcnemar_pvalue(b_wins, c_wins)

    tier_a_all = [r for r in records if str(r.get("tier", "")).upper() == "A"]
    tier_b_all = [r for r in records if str(r.get("tier", "")).upper() == "B"]
    all_trials: dict[str, list[bool]] = {}
    for r in records:
        all_trials.setdefault(str(r.get("task_id", "")), []).append(bool(r.get("success", False)))

    return {
        "arms": arms_summary,
        "paired_tasks": len(common_tasks),
        "tier_a_sr": _mean_rate(tier_a_all, "success"),
        "tier_b_sr": _mean_rate(tier_b_all, "success"),
        "sr": _mean_rate(records, "success"),
        "pass_at_k": compute_pass_at_k(all_trials, k),
        "ptr": _mean_rate(records, "ptr"),
        "otr": _mean_rate(records, "otr"),
        "rrr": _mean_rate(records, "rrr"),
        "ror": _mean_rate(records, "ror"),
        "paired_latency_delta_ci": {
            "mean": mean_delta,
            "ci_low": ci_low,
            "ci_high": ci_high,
        },
        "mcnemar_discordant": {"b_only_success": b_wins, "a_only_success": c_wins},
        "mcnemar_p_value": mcnemar_p,
    }


def _format_markdown(summary: dict[str, Any]) -> str:
    lines = [
        "# Sora-RealEval-20 Analysis Report",
        "",
        "## Per-Arm Summary",
        "",
        "| Arm | Records | Tasks | Wall E2E P50 (ms) | Wall E2E P90 (ms) | Critical Path P50 (ms) | Critical Path P90 (ms) | Tier-A SR | Tier-B SR | Overall SR | pass^k | PTR | OTR | RRR | ROR |",
        "| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for arm_name in ("A", "B"):
        a = summary["arms"][arm_name]
        lines.append(
            f"| {arm_name} | {a['n_records']} | {a['n_tasks']} | "
            f"{a['wall_e2e_p50_ms']:.1f} | {a['wall_e2e_p90_ms']:.1f} | "
            f"{a['critical_path_p50_ms']:.1f} | {a['critical_path_p90_ms']:.1f} | "
            f"{a['tier_a_sr']:.3f} | {a['tier_b_sr']:.3f} | {a['sr']:.3f} | {a['pass_at_k']:.3f} | "
            f"{a['ptr']:.3f} | {a['otr']:.3f} | {a['rrr']:.3f} | {a['ror']:.3f} |"
        )

    ci = summary["paired_latency_delta_ci"]
    disc = summary["mcnemar_discordant"]
    lines.extend(
        [
            "",
            "## Paired Comparison (B - A)",
            "",
            f"- **Paired tasks**: {summary['paired_tasks']}",
            f"- **Latency delta (B - A, ms)**: mean `{ci['mean']:.1f}` (95% bootstrap CI: `[{ci['ci_low']:.1f}, {ci['ci_high']:.1f}]`)",
            f"- **McNemar exact p-value**: `{summary['mcnemar_p_value']:.4f}` (B-only={disc['b_only_success']}, A-only={disc['a_only_success']})",
        ]
    )
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Analyze SoraLog telemetry from Sora-RealEval-20 runs."
    )
    parser.add_argument("--input", required=True, help="Path to captured SoraLog file.")
    parser.add_argument(
        "--format",
        choices=("markdown", "json"),
        default="markdown",
        help="Output format (default: markdown).",
    )
    parser.add_argument(
        "--k",
        type=int,
        default=3,
        help="k parameter for pass^k metric (default: 3).",
    )
    args = parser.parse_args(argv)

    input_path = Path(args.input)
    text = input_path.read_text(encoding="utf-8")
    records = parse_soralog_lines(text.splitlines())
    summary = summarize_experiment(records, k=args.k)

    if args.format == "json":
        print(json.dumps(summary, indent=2, ensure_ascii=False))
    else:
        print(_format_markdown(summary), end="")
    return 0


if __name__ == "__main__":
    sys.exit(main())
