# Sora-RealEval-20 Real-Device Evaluation Protocol

`Sora-RealEval-20` is Sora's anti-cheat, real-device latency and regression smoke suite aligned with `Sora_v7_roadmap.md` (§5).

> **Sample-size honesty note**: For a binary benchmark with `n = 20` tasks, the unpaired standard error at 50% SR is ~±11.2% (**95% CI ≈ ±22%**). Treat `Sora-RealEval-20` as a **latency and regression smoke suite**, not a precision SR leaderboard.

## Contents

- `tasks_20.json` — 20 structured tasks across Groups A–E, split into **Tier-A** (fast-path / Tier-0 / native text-only / safety gate) and **Tier-B** (complex visual / multi-step / recovery).
- `analyze_soralog.py` — Python 3 standard-library-only telemetry analyzer supporting both JSON and `key=value` `SoraLog` payloads.

## 1. Device Setup (`1x` System Animation)

Always evaluate with real user animation scales (`1x`). If you run `0x` for lab diagnostics, report it in a separate table and never mix the two.

```bash
adb shell settings put global window_animation_scale 1.0
adb shell settings put global transition_animation_scale 1.0
adb shell settings put global animator_duration_scale 1.0
```

Record before each session:
- Device model, Android version, ROM build, resolution/DPR
- Network type, RTT, packet loss
- Battery level, charging state, SoC temperature (add cool-down gaps to avoid thermal throttling drift)

## 2. Paired Interleaved A/B Protocol (`k >= 3`)

1. Run baseline (**Arm A**) and candidate (**Arm B**) in **interleaved order** on the **same random parameter seeds** to cancel API drift and thermal drift:
   - Trial 1: `A` then `B`
   - Trial 2: `B` then `A`
   - Trial 3: `A` then `B` (`k >= 3` required; `k = 5` recommended for critical releases)
2. For each task, execute `init -> reset -> teardown` as specified in `tasks_20.json`.
3. Respect `state_mode`:
   - `cold`: force-stop target app and clear relevant replay/KV state before running.
   - `warm`: preserve warmed app process / replay cache from the preceding setup step.
4. **External oracle only**: Never score success using the agent's self-reported `done.text`.
   - **Tier-A**: Verify via ADB (`dumpsys`, `settings get`, alarm/clock state, exact numeric readback).
   - **Tier-B**: Verify via de-identified terminal screenshots and low-level action logs (strip CoT and `done.text`).
   - Always report **Tier-A SR** and **Tier-B SR** separately.

## 3. Capturing `SoraLog`

Clear logcat before each run and capture `SoraLog` lines:

```bash
adb logcat -c
adb logcat -s SoraLog > soralog_ab.txt
```

`analyze_soralog.py` accepts either format:

- **JSON payload**:
  ```text
  SoraLog: {"task_id": "A08", "arm": "A", "tier": "A", "trial": 1, "success": true, "e2e_ms": 2100, "capture_ms": 0, "encode_ms": 0, "net_ms": 900, "decode_ms": 350, "action_ms": 80, "settle_ms": 110, "ptr": 0, "otr": 0, "rrr": 1.0, "ror": 1.0}
  ```
- **Key=value payload**:
  ```text
  SoraLog: task_id=B01 arm=A tier=B trial=1 success=true e2e_ms=2100 capture_ms=120 encode_ms=40 net_ms=900 decode_ms=350 action_ms=80 settle_ms=110 ptr=0 otr=0 rrr=0 ror=0
  ```

## 4. Analyzing Results

Markdown report:

```bash
python3 tools/realeval20/analyze_soralog.py --input soralog_ab.txt --format markdown
```

Machine-readable JSON:

```bash
python3 tools/realeval20/analyze_soralog.py --input soralog_ab.txt --format json
```

Metrics produced:
- **Dual-metric E2E**: `wall_e2e_p50_ms` / `wall_e2e_p90_ms` vs non-overlapping `critical_path_p50_ms` / `critical_path_p90_ms` (`capture_ms + encode_ms + net_ms + decode_ms + action_ms + settle_ms`)
- **Separated SR**: `tier_a_sr`, `tier_b_sr`, overall `sr`, and `pass_at_k` (default `k=3`)
- **Trajectory hygiene**: `ptr` (premature termination), `otr` (overdue termination), `rrr` (reverse redundancy ratio), `ror` (reasonable operation ratio)
- **Paired stats**: `paired_latency_delta_ci` (`B - A`, deterministic bootstrap `n=2000, seed=42`) and exact two-sided `mcnemar_p_value`
