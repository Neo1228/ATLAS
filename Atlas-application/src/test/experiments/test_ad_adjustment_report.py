"""EXP-224 판정 회귀: 누락과 집계 분모를 바꾸는 오류를 DB 실행 전에 검출한다."""

import csv
import json
import tempfile
import unittest
from pathlib import Path

from ad_adjustment_report import evaluate, latency, quantiles, summarize


def sample(n):
    row = {"n": str(n), "due_ns": "0", "start_ns": "1000", "before_commit_ns": "1200",
           "returned_ns": "2000", "width": "1", "result": "committed"}
    commit = {"n": str(n), "refund_commit": "2026-12-16T00:00:00Z",
              "adjustment_commit": "2026-12-16T00:00:01Z", "observed": "2026-12-16T00:00:01.100Z",
              "previous_miss_ns": "4000", "poll_end_ns": "1100002000", "visible": "true"}
    return row, commit


def write_csv(path, rows):
    with path.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)


def fixture(root, page, matrix="pilot"):
    path = root / f"{matrix}-{page}"
    count = 600 if matrix == "ab" else 12
    history = 0 if matrix == "ab" else 10
    path.mkdir()
    offset = 0 if page == 200 else 2
    data = {
        "finished": True, "seed": 1339, "observedUntilNs": 1_200_000_000,
        "run": {"matrix": matrix, "load": "burst", "phase": "before", "history": history,
                "targets": count, "width": 1, "pair": 1, "page": page},
        "start": f"2026-12-16T00:00:0{offset}Z", "finish": f"2026-12-16T00:00:0{offset + 1}Z",
        "failures": 0, "replayInserted": 0, "replayNanos": 123, "nanoCpus": 2_000_000_000,
        "memory": 4 << 30, "heapLimit": 1 << 30, "jdk": "25.0.5",
        "db": {"fsync": "on", "commit_clock": "on"}, "original": "digest", "counts": [],
        "paidAt": "2026-11-15", "os": "os", "imageId": "id", "revision": "sha",
        "before": {"dbCpuStat": "usage_usec 100"}, "after": {"dbCpuStat": "usage_usec 200"},
    }
    (path / "config.json").write_text(json.dumps(data))
    (path / "statements.json").write_text('[{"rows":11}]')
    (path / "plans.json").write_text("[1,2,3]")
    inputs, commits = zip(*(sample(i) for i in range(count)))
    write_csv(path / "input.csv", inputs)
    write_csv(path / "commits.csv", commits)
    write_csv(path / "cycles.csv", [{"phase": "reconcileConversionAdjustments", "result": 1, "errors": 0,
                                     "reservation_locks": history + count, "queries": 42, "pages": 1,
                                     "start_ns": 1, "end_ns": 100}])
    write_csv(path / "waits.csv", [{"db_lock": 0, "waiting": 0}])
    write_csv(path / "diff.csv", [{"stage": stage, "missing": 0, "extra": 0, "duplicates": 0,
                                    "wrong_net": 0, "original_changed": "false", "new_rows": count,
                                    "new_micros": -10_000_000_000 * count} for stage in ("drained", "replay")])
    return path


class ReportTest(unittest.TestCase):
    def test_nearest_rank_and_idle(self):
        self.assertEqual(quantiles(range(1, 101)), {"p50": 50, "p95": 95, "p99": 99})
        self.assertIsNone(latency([], [], 1)["visible_s"]["p95"])

    def test_pending_and_rejected_stay_in_denominator(self):
        inputs, commits = zip(*(sample(i) for i in range(20)))
        commits[-1]["visible"] = "false"
        inputs[-2]["result"] = "Timeout"
        stats = latency(inputs, commits, 3_000_002_000)
        self.assertEqual((stats["pending"], stats["rejected_or_unknown"]), (1, 1))
        self.assertEqual(stats["visible_s"]["p95"], "+inf")
        self.assertEqual(stats["visible_complete_s"]["p95"], 1.1)
        self.assertEqual(stats["commit_complete_s"]["p95"], 1)
        self.assertEqual(stats["oldest_pending_s"], 3)
        self.assertAlmostEqual(stats["over_60s_fraction"], .1)

    def test_missing_timestamp_only_yields_bounds(self):
        row, result = sample(1)
        result["adjustment_commit"] = ""
        stats = latency([row], [result], 2_000_000_000)
        self.assertEqual(stats["visible_s"]["p95"], "+inf")
        self.assertEqual(stats["fallback"][0]["min_s"], .000002)
        self.assertAlmostEqual(stats["fallback"][0]["max_s"], 1.1000008)

    def test_reversed_clock_or_duplicate_is_invalid(self):
        row, result = sample(1)
        result["observed"] = result["refund_commit"]
        with self.assertRaises(ValueError):
            latency([row], [result], 1)
        with self.assertRaises(ValueError):
            latency([row, row], [result], 1)

    def test_no_evidence_or_partial_pair_never_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.assertTrue(evaluate(root)["invalid"])
            fixture(root, 200)
            self.assertTrue(evaluate(root)["invalid"])
            path = fixture(root, 600)
            valid = evaluate(root)
            self.assertFalse(valid["invalid"])
            self.assertFalse(valid["complete_conditions"])
            self.assertEqual(valid["pairs"][0]["source_p95_B_over_A"], 1)
            self.assertFalse(any(r["failures"] for r in valid["runs"]))
            config = json.loads((path / "config.json").read_text())
            config["original"] = "different"
            (path / "config.json").write_text(json.dumps(config))
            self.assertTrue(evaluate(root)["invalid"])

    def test_replay_growth_and_slow_source_are_not_success(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture(root, 200, "ab")
            path = fixture(root, 600, "ab")
            config = json.loads((path / "config.json").read_text())
            config["replayInserted"] = 1
            (path / "config.json").write_text(json.dumps(config))
            rows = [sample(i)[0] for i in range(600)]
            for row in rows:
                row["returned_ns"] = "3000"
            write_csv(path / "input.csv", rows)
            failures = evaluate(root)["runs"][1]["failures"]
            self.assertEqual(len(failures), 2)


    def test_combined_scheduler_timing_is_not_direct_adjustment_timing(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = fixture(Path(tmp), 200)
            config = json.loads((path / "config.json").read_text())
            config["schedulerEntry"] = "reconcileForClose"
            (path / "config.json").write_text(json.dumps(config))
            with (path / "cycles.csv").open() as handle:
                replay = next(csv.DictReader(handle))
            self.assertIn("스케줄러 대조 자료 불일치", summarize(path)[1]["failures"])
            tick = {**replay, "phase": "reconcileForClose", "result": "ok"}
            write_csv(path / "cycles.csv", [tick, replay])
            result = summarize(path)[1]
            self.assertFalse(result["failures"])
            self.assertEqual(result["polls"], 2)
            self.assertIsNone(result["first_adjustment_s"])
            self.assertIsNotNone(result["first_scheduled_reconcile_s"])
            tick["reservation_locks"] = 21
            tick["result"] = "error"
            write_csv(path / "cycles.csv", [tick, replay])
            self.assertCountEqual(summarize(path)[1]["failures"],
                                  ["회차 오류 또는 재검사 추가분", "전체 순회 잠금 수 불일치"])

    def test_swapped_arm_order_invalidates_a_pair(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture(root, 200)
            path = fixture(root, 600)
            config = json.loads((path / "config.json").read_text())
            config["start"] = "2026-12-16T00:00:00Z"
            (path / "config.json").write_text(json.dumps(config))
            self.assertTrue(evaluate(root)["invalid"])


if __name__ == "__main__":
    unittest.main()
