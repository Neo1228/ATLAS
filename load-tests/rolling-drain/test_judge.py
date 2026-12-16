"""서버·부하 실행 없이 판정식의 양성·음성 대조만 검증한다."""
import json
import pathlib
import tempfile
import unittest

from judge import evaluate, evaluate_load, evaluate_protocol, quantiles, recovery


class VerdictTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = pathlib.Path(tmp.name)

    def test_empty_input_is_not_a_pass(self):
        verdict = evaluate(self.path, 60, 45)
        self.assertFalse(verdict["passed"])
        self.assertEqual(len(verdict["missing"]), 120)

    def test_nearest_rank_preserves_the_tail(self):
        self.assertEqual(quantiles(range(1, 101)), {"n": 100, "p50": 50, "p95": 95, "p99": 99})
        self.assertEqual(quantiles([]), {"n": 0})

    def test_recovery_needs_two_spaced_successes_before_cutoff(self):
        def sample(seconds, ok=True):
            return dict(seconds=seconds, ready=True, business=ok)
        self.assertIsNone(recovery([sample(1), sample(2)], 60))
        self.assertIsNone(recovery([sample(58), sample(61)], 60))
        self.assertEqual(recovery([sample(0), sample(3, False), sample(6), sample(9)], 60), (6, 9))

    def protocol(self, arm, tail):
        events = ["A ENTER p1 rid", "A WRITE p1 200 false", "UPSTREAM p1 rid 200", "RECEIVED p1 200", "SNAPSHOT synthetic",
                  "B BLOCKED 0", "A BLOCKED 1", "CLAIM_STOP"] + tail
        doc = dict(cell="P3b", pair=1, arm=arm, seed=1337, passed=True, offered=2, effects=0,
                   events=[dict(ns=i, event=line) for i, line in enumerate(events)])
        target = self.path / "sample.json"
        target.write_text(json.dumps(doc))
        return evaluate_protocol(target)

    def test_batch_only_guard_is_caught_even_if_the_writer_claims_success(self):
        self.assertFalse(self.protocol("guarded", ["A CLAIM 1 second token"])["passed"])
        self.assertTrue(self.protocol("mutation", ["A CLAIM 1 second token"])["passed"])
        self.assertFalse(self.protocol("mutation", ["A SKIPPED 1", "B CLAIM 0 second new"])["passed"])
        self.assertTrue(self.protocol("guarded", ["A SKIPPED 1", "B CLAIM 0 second new"])["passed"])

    def test_guard_cannot_mask_missing_survivor_or_unmatched_response(self):
        self.assertFalse(self.protocol("guarded", ["A SKIPPED 1"])["passed"])
        self.assertFalse(self.protocol("guarded", ["A SKIPPED 1", "B CLAIM 0 second new", "A ENTER p2 id"])["passed"])

    def synthetic(self):
        rows = [{"event": "main"}, {"event": "sample", "metrics": ["process_cpu_usage 1"]},
                {"event": "route", "generation": 1, "nodes": ["A"]}]
        orders = []
        for n in range(180):
            session = f"m{n}"
            checkout = f"hash{n}"
            orders.append(dict(session=session, checkout=checkout, state="RESERVED", order="RESERVED", quantity=1))
            for stage in ("cart", "checkout", "get0"):
                seq = session + "_" + stage
                rows += [dict(event="assign", node="A", seq=seq, fresh=n % 2 == 0, generation=1,
                              stage=stage, session=session),
                         dict(event="entered", node="A", seq=seq, request_id=seq, ns=0),
                         dict(event="write", seq=seq, status=200),
                         dict(event="received", seq=seq, request_id=seq, status=200, reused=n % 2 == 1,
                              state="RESERVED", checkout=checkout, elapsed_ns=500)]
        doc = dict(cell="L0", arm="B1", pair=1, seed=1337, grace=45, seconds=180, rate=1, offered=180,
                   finished=True, exit=0, warm_exit=0, orders=orders, payments=0, migrations=1,
                   stock=[1000, 820, 180, 0])
        metrics = {"metrics": {"offered": {"count": 180}, "reserved": {"count": 180}}}
        (self.path / "m.json").write_text(json.dumps(metrics))
        return rows, doc

    def verdict(self, rows, doc):
        (self.path / "events.jsonl").write_text("\n".join(map(json.dumps, rows)))
        (self.path / "result.json").write_text(json.dumps(doc))
        return evaluate_load(self.path, 60, 45)

    def test_accepted_but_lost_response_remains_a_loss_even_if_the_order_exists(self):
        rows, doc = self.synthetic()
        self.assertTrue(self.verdict(rows, doc)["passed"])
        rows.pop()
        verdict = self.verdict(rows, doc)
        self.assertFalse(verdict["passed"])
        self.assertEqual(verdict["losses"], 1)
        self.assertIn("client_loss", verdict["errors"])

    def test_wrong_generation_and_paid_or_duplicate_orders_are_rejected(self):
        rows, doc = self.synthetic()
        rows[3]["generation"] = 0
        doc["orders"][0]["checkout"] = doc["orders"][1]["checkout"]
        doc["payments"] = 1
        verdict = self.verdict(rows, doc)
        self.assertEqual(set(verdict["errors"]), {"excluded_route", "reservation_mismatch", "database"})

    def test_partial_result_and_missing_negative_control_are_invalid(self):
        rows, doc = self.synthetic()
        doc.update(cell="L3a")
        self.assertIn("negative_control", self.verdict(rows, doc)["errors"])
        doc["finished"] = False
        self.assertFalse(self.verdict(rows, doc)["valid"])


if __name__ == "__main__":
    unittest.main()
