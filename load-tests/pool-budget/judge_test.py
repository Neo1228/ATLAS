"""외부 서비스나 k6 없이 판정기의 음성 대조군을 고정한다."""

import unittest

from judge import check_case, first_reserved, schedule, traffic
from observe import format_prometheus, read_metrics


class PoolBudgetJudgeTest(unittest.TestCase):
    def test_golden_fails_even_if_duplicate_masks_missing_phase(self):
        expected = {"decision": "OVER", "series": {"SERVER:app": [40, 60, 40]}, "limits": {"SERVER:app": 59}}
        row = {"kind": "SERVER", "target": "app", "demand": 40, "limit": 59, "headroom": 19,
               "decision": "WITHIN", "phase": "stable", "reasons": []}
        overlap = {**row, "phase": "overlap", "demand": 60, "headroom": -1}
        report = {"decision": "OVER", "rows": [row, row, overlap]}
        self.assertEqual(check_case(report, expected), {"missing": 1, "duplicates": 1, "missedOver": 1})
        report["rows"] = [row, {**overlap, "decision": "OVER"}, {**row, "phase": "replaced"}]
        self.assertEqual(check_case(report, expected), {})

    def test_retry_and_transport_errors_never_increase_the_denominator(self):
        ops = ["search"] * 4 + ["status"] * 3 + ["checkout"] * 2 + ["reservation"]
        samples = [{"operation": op, "retry": False, "seq": i, "ms": 1.0,
                    "status": 503 if i == 7 else 202, "retryAfter": i == 7} for i, op in enumerate(ops)]
        samples.append({**samples[7], "retry": True, "status": 200})
        result = traffic(samples, {"iterations": 10, "dropped": 10}, 20)
        self.assertEqual(result["notStarted"], 10)
        self.assertEqual(result["retries"], 1)
        self.assertEqual(result["operations"]["checkout"]["attempts"], 2)
        self.assertEqual(result["operations"]["checkout"]["retryAfter503"], 1)
        self.assertRaises(ValueError, traffic, samples + [samples[-1]], {"iterations": 10, "dropped": 0}, 20)

    def test_first_committed_reservation_before_deadline_survives_later_expiry(self):
        samples = [{"seq": i, "operation": "checkout", "retry": False} for i in (7, 8, 17)]
        ledger = {"evidence": [{"key": "pb-co-0", "commitMs": 100, "state": "EXPIRED"},
                               {"key": "pb-co-1", "commitMs": 100.001, "state": "RESERVED"},
                               {"key": "pb-co-2", "commitMs": None, "state": "RESERVATION_PENDING"}],
                  "submitted": 3, "missingTimestamp": 0, "deadline": 100, "first": 1, "duplicate": 0,
                  "unmatched": 0, "directDuplicates": 0, "expiredAfter": 1, "pending": 1, "failed": 1,
                  "direct": 2, "directReserved": 2}
        result = first_reserved(ledger, samples, 4)
        self.assertEqual(result["rate"], 0.25)
        self.assertEqual(result["notCommitted"], 1)
        self.assertEqual(result["expiredAfter"], 1)
        self.assertEqual(first_reserved({**ledger, "duplicate": 1}, samples, 4)["violations"], ["duplicate"])
        self.assertRaises(ValueError, first_reserved, {**ledger, "missingTimestamp": 1}, samples, 4)

    def test_missing_gauge_does_not_emit_a_zero(self):
        text = ('atlas_budget_pool_max{role="primary"} 10\n'
                'hikaricp_connections_timeout_total{pool="reservation-status-read"} 2\n'
                'atlas_budget_pool_pending{role="primary"} NaN\n'
                'atlas_order_inventory_recovery_oldest_due_age_seconds{stage="reservation"} 7\n')
        node = read_metrics(text)
        self.assertEqual(node, {"primary:max": 10.0, "reservation-status:timeouts": 2.0, "recoveryAge": 7.0})
        export = format_prometheus({"phase": "stable", "nodes": {"old1": node}, "db": {}}, [])
        self.assertNotIn("pending", export)
        self.assertIn('atlas_budget_observed_timeouts{role="reservation-status"} 2.0', export)

    def test_counterbalanced_schedule(self):
        runs = schedule(["same", "split", "pooled"], 3)
        self.assertEqual(len(runs), 18)
        self.assertEqual("".join(run["arm"] for run in runs), "ABBAAB" * 3)


if __name__ == "__main__":
    unittest.main()
