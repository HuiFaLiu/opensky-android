import unittest
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from analyze_soralog import (
    compute_mcnemar_pvalue,
    compute_paired_bootstrap_ci,
    compute_pass_at_k,
    parse_soralog_lines,
    summarize_experiment,
)


class TestAnalyzeSoraLog(unittest.TestCase):
    def test_parse_soralog_lines_json_and_kv_and_ignores_unrelated(self):
        lines = [
            '12-25 10:00:00.123 I/ActivityManager( 1234): Displayed com.example/.Main',
            '12-25 10:00:01.000 I/SoraLog ( 5678): {"task_id":"A01","arm":"A","tier":"A","trial":1,"success":true,"e2e_ms":1200,"capture_ms":100,"encode_ms":40,"net_ms":600,"decode_ms":200,"action_ms":80,"settle_ms":100,"ptr":0,"otr":0,"rrr":0,"ror":0}',
            '12-25 10:00:02.000 I/SoraLog ( 5678): task_id=B01 arm=B tier=B trial=2 success=false e2e_ms=2150 capture_ms=90 encode_ms=30 net_ms=900 decode_ms=350 action_ms=80 settle_ms=110 ptr=1 otr=0 rrr=1 ror=0',
            'random noise line without tag',
        ]
        records = parse_soralog_lines(lines)
        self.assertEqual(len(records), 2)
        self.assertEqual(records[0]["task_id"], "A01")
        self.assertEqual(records[0]["arm"], "A")
        self.assertTrue(records[0]["success"])
        self.assertEqual(records[1]["task_id"], "B01")
        self.assertEqual(records[1]["arm"], "B")
        self.assertFalse(records[1]["success"])
        self.assertEqual(records[1]["e2e_ms"], 2150)

    def test_compute_paired_bootstrap_ci_deterministic_negative_and_empty(self):
        deltas = [-350.0, -420.0, -280.0, -510.0, -390.0, -310.0]
        mean1, lo1, hi1 = compute_paired_bootstrap_ci(deltas, n_resamples=1000, seed=42)
        mean2, lo2, hi2 = compute_paired_bootstrap_ci(deltas, n_resamples=1000, seed=42)
        self.assertEqual((mean1, lo1, hi1), (mean2, lo2, hi2))
        self.assertLess(mean1, 0.0)
        self.assertLess(lo1, 0.0)
        self.assertLess(hi1, 0.0)
        self.assertLessEqual(lo1, mean1)
        self.assertLessEqual(mean1, hi1)

        empty_res = compute_paired_bootstrap_ci([], n_resamples=500, seed=42)
        self.assertEqual(empty_res, (0.0, 0.0, 0.0))

    def test_compute_mcnemar_pvalue(self):
        self.assertAlmostEqual(compute_mcnemar_pvalue(0, 0), 1.0, places=6)
        self.assertAlmostEqual(compute_mcnemar_pvalue(5, 5), 1.0, places=6)
        p_sig = compute_mcnemar_pvalue(0, 10)
        self.assertLess(p_sig, 0.05)
        self.assertGreater(p_sig, 0.0)

    def test_compute_pass_at_k_strict_all_k_pass(self):
        trials = {
            "A01": [True, True, True],
            "A02": [True, False, True],
            "B01": [True, True, True],
            "B02": [True, True],  # fewer than k=3 trials, excluded
        }
        self.assertAlmostEqual(compute_pass_at_k(trials, k=3), 2.0 / 3.0, places=6)
        self.assertEqual(compute_pass_at_k({}, k=3), 0.0)

    def test_summarize_experiment_metrics_and_stats(self):
        records = [
            # Arm A (baseline)
            {"task_id": "A01", "arm": "A", "tier": "A", "trial": 1, "success": True,  "e2e_ms": 1400, "capture_ms": 120, "encode_ms": 50, "net_ms": 700, "decode_ms": 220, "action_ms": 80, "settle_ms": 130, "ptr": 0, "otr": 0, "rrr": 0, "ror": 0},
            {"task_id": "A01", "arm": "A", "tier": "A", "trial": 2, "success": True,  "e2e_ms": 1500, "capture_ms": 120, "encode_ms": 50, "net_ms": 750, "decode_ms": 240, "action_ms": 80, "settle_ms": 140, "ptr": 0, "otr": 0, "rrr": 0, "ror": 0},
            {"task_id": "B01", "arm": "A", "tier": "B", "trial": 1, "success": False, "e2e_ms": 3200, "capture_ms": 150, "encode_ms": 60, "net_ms": 1600, "decode_ms": 500, "action_ms": 100, "settle_ms": 200, "ptr": 1, "otr": 0, "rrr": 1, "ror": 1},
            {"task_id": "B01", "arm": "A", "tier": "B", "trial": 2, "success": False, "e2e_ms": 3100, "capture_ms": 150, "encode_ms": 60, "net_ms": 1550, "decode_ms": 480, "action_ms": 100, "settle_ms": 200, "ptr": 0, "otr": 1, "rrr": 1, "ror": 0},
            # Arm B (candidate)
            {"task_id": "A01", "arm": "B", "tier": "A", "trial": 1, "success": True,  "e2e_ms": 900,  "capture_ms": 0,   "encode_ms": 0,  "net_ms": 500, "decode_ms": 150, "action_ms": 80, "settle_ms": 60,  "ptr": 0, "otr": 0, "rrr": 0, "ror": 0},
            {"task_id": "A01", "arm": "B", "tier": "A", "trial": 2, "success": True,  "e2e_ms": 950,  "capture_ms": 0,   "encode_ms": 0,  "net_ms": 520, "decode_ms": 160, "action_ms": 80, "settle_ms": 60,  "ptr": 0, "otr": 0, "rrr": 0, "ror": 0},
            {"task_id": "B01", "arm": "B", "tier": "B", "trial": 1, "success": True,  "e2e_ms": 2100, "capture_ms": 100, "encode_ms": 40, "net_ms": 1000, "decode_ms": 320, "action_ms": 90, "settle_ms": 110, "ptr": 0, "otr": 0, "rrr": 0, "ror": 0},
            {"task_id": "B01", "arm": "B", "tier": "B", "trial": 2, "success": True,  "e2e_ms": 2050, "capture_ms": 100, "encode_ms": 40, "net_ms": 980, "decode_ms": 300, "action_ms": 90, "settle_ms": 110, "ptr": 0, "otr": 0, "rrr": 0, "ror": 0},
        ]
        summary = summarize_experiment(records, k=2)
        self.assertEqual(summary["paired_tasks"], 2)
        self.assertAlmostEqual(summary["arms"]["A"]["tier_a_sr"], 1.0, places=6)
        self.assertAlmostEqual(summary["arms"]["A"]["tier_b_sr"], 0.0, places=6)
        self.assertAlmostEqual(summary["arms"]["B"]["tier_a_sr"], 1.0, places=6)
        self.assertAlmostEqual(summary["arms"]["B"]["tier_b_sr"], 1.0, places=6)
        self.assertAlmostEqual(summary["arms"]["B"]["pass_at_k"], 1.0, places=6)
        self.assertAlmostEqual(summary["arms"]["A"]["ptr"], 0.25, places=6)
        self.assertAlmostEqual(summary["arms"]["A"]["otr"], 0.25, places=6)
        self.assertAlmostEqual(summary["arms"]["A"]["rrr"], 0.5, places=6)
        self.assertAlmostEqual(summary["arms"]["A"]["ror"], 0.25, places=6)
        self.assertLess(summary["arms"]["B"]["wall_e2e_p50_ms"], summary["arms"]["A"]["wall_e2e_p50_ms"])
        self.assertLess(summary["arms"]["B"]["critical_path_p50_ms"], summary["arms"]["A"]["critical_path_p50_ms"])
        self.assertLess(summary["paired_latency_delta_ci"]["mean"], 0.0)
        self.assertGreaterEqual(summary["mcnemar_p_value"], 0.0)
        self.assertLessEqual(summary["mcnemar_p_value"], 1.0)


if __name__ == "__main__":
    unittest.main()
