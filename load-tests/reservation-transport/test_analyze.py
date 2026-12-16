"""Synthetic evidence only. No Docker/Java/network or prior results required."""
import tempfile
import unittest
from pathlib import Path

from analyze import (
    LOCATION,
    POST,
    SELLER,
    Invalid,
    Violation,
    clock_bound,
    cohort,
    collector_impact,
    compare,
    cpu,
    events,
    inventory,
    protocols,
    stable,
    trace,
)
from run import schedule
from stack import capture_worker, identity

RUN = identity(20261216, "pair-01", "measure")
OID = RUN[:8] + "-0000-4000-8000-000000000000"
KEY = RUN + "-i0"
REMOTE = "wf:" + LOCATION


def record(version, state, t):
    return {"order_id": OID, "workflow_id": "wf", "logical_key": KEY, "version": str(version),
                "event_type": "RESERVATION_" + state, "occurred_ms": "1001", "commit_ms": str(t),
                "location_id": LOCATION, "seller_id": SELLER, "sku_id": "hot-coordinator-" + RUN, "quantity": "1",
                "remote_key": REMOTE, "remote_id": "hold"}


def stock():
    return {"location_id": LOCATION, "seller_id": SELLER, "sku_id": "hot-coordinator-" + RUN,
                "initial_capacity": "1", "available_quantity": "0", "reserved_quantity": "1", "claimed_quantity": "0",
                "quantity": "1", "order_id": OID, "reservation_id": "hold", "status": "RESERVED", "remote_key": REMOTE}


def history(t=2000):
    return [record(1, "PENDING", 1005), record(2, "RESERVED", t)]


def request():
    return {OID: {"key": KEY, "workflow": "wf", "start": 1000, "status": 202, "outcome": "ok"}}


def sample(t, ns):
    return {"ms": t, "cpu_ns": ns, "boot": "1", "pool": "main", "active": 1, "waiting": 1, "heap_bytes": 10,
                "gc_ms": 30, "throttled_us": 2}


def arm(name, cost, **changes):
    return dict({"arm": name, "cost": cost, "rate": 50, "runId": RUN, "p95": 33, "p99": 50,
                     "completionFraction": 1, "errorFraction": 0, "unstable": []}, **changes)


class EvidenceTest(unittest.TestCase):
    def test_reversed_arrival_order_identical_business_and_clock_results(self):
        raw = history()
        self.assertEqual(events(raw, 2000), events(reversed(raw), 2000))
        result = cohort(request(), events(raw, 2000), 1000, dropped=1)
        self.assertEqual((result["completed"], result["p95"], result["offered"]), (1, 1000, 2))
        self.assertEqual(result["cross"], {"202/RESERVED": 1, "DROPPED": 1})

    def test_trigger_time_is_not_completion_and_cutoff_is_inclusive(self):
        for t, completed in [(181000, 1), (181001, 0)]:
            result = cohort(request(), events(history(t), 181000), 1000, 0)
            self.assertEqual(result["completed"], completed)
            self.assertEqual(result["censored"], 1 - completed)
            self.assertEqual(result["steadyPerSecond"], 0)
            if not completed:
                self.assertEqual(result["maxCensoredAgeMs"], 180000)
                self.assertIsNone(result["p95"])

    def test_event_gaps_null_timestamps_and_duplicate_reserved_do_not_pass(self):
        for bad in [history()[1:], [history()[0], dict(history()[1], commit_ms="")],
                    [history()[0], dict(history()[1], commit_ms="1004")]]:
            with self.assertRaises(Invalid):
                events(bad, 181000)
        with self.assertRaises(Violation):
            events(history() + [record(3, "RESERVED", 3000)], 181000)
        with self.assertRaises(Violation):
            events([history()[0], dict(history()[1], workflow_id="other")], 181000)

    def test_expired_reservation_remains_a_first_completion_not_current_stock(self):
        workflows = events(history(), 181000)
        terminal = dict(stock(), available_quantity="1", reserved_quantity="0", status="EXPIRED")
        self.assertEqual(inventory([terminal], workflows, RUN, 1)["reserved"], 0)
        self.assertEqual(cohort(request(), workflows, 1000, 0)["completed"], 1)

    def test_effects_match_one_location_seller_sku_reservation_and_active_quantity(self):
        workflows = events(history(), 181000)
        for invalid in [[stock(), stock()], [dict(stock(), seller_id="unexpected")],
                        [dict(stock(), reservation_id="other")], [dict(stock(), status="EXPIRED")],
                        [dict(stock(), available_quantity="-1")], [dict(stock(), quantity="2")]]:
            with self.assertRaises(Violation):
                inventory(invalid, workflows, RUN, 1)

    def test_transport_and_business_failures_are_a_union_not_a_sum(self):
        req = request()
        req[OID].update(outcome="transport", status=0, workflow="")
        result = cohort(req, events([history()[0], record(2, "FAILED", 2000)], 181000), 1000, 4)
        self.assertEqual(result["errors"], 1)
        self.assertEqual(result["errorFraction"], .2)
        self.assertEqual(result["cross"]["0/FAILED"], 1)
        self.assertEqual(cohort(req, {}, 1000, 0)["states"]["NO_ROW"], 1)
        with self.assertRaises(Violation):
            cohort(request(), {}, 1000, 0)

    def test_protocol_must_be_observed_on_real_completion_and_overlap_is_half_open(self):
        workflows = events(history(), 181000)
        log = [f"{a} {b} POST {POST} 201 HTTP/2.0 4088 {REMOTE}"
               for a, b in ((1005, 1009), (1009, 1030), (1030, 1030))]
        self.assertEqual(protocols(log, "HTTP/2.0", workflows, 1000, 181000)["peakOverlapPerPort"], 1)
        ambiguous = [log[0].replace("1009", "1011"), *log[1:]]
        self.assertEqual(protocols(ambiguous, "HTTP/2.0", workflows, 1000, 181000)["peakOverlapPerPort"], 2)
        for negative in [[], [log[0].replace("POST", "GET")], [log[0].replace("HTTP/2.0", "HTTP/1.1")],
                         [log[0].replace("201", "503")]]:
            with self.assertRaises(Invalid):
                protocols(negative, "HTTP/2.0", workflows, 1000, 181000)

    def test_http2_upgrade_is_counted_separately_and_requires_same_follow_up(self):
        workflows = events(history(), 181000)
        upgrade = f"1005 1005 POST {POST} 101 HTTP/1.1 4088 {REMOTE}"
        success = f"1025 1100 POST {POST} 201 HTTP/2.0 4088 {REMOTE}"
        result = protocols([upgrade, success], "HTTP/2.0", workflows, 1000, 181000)
        self.assertEqual(result["protocols"], {"HTTP/2.0": 1})
        self.assertEqual(result["upgradeTransitions"], 1)
        for wrong in ([upgrade], [upgrade, upgrade, success],
                      [upgrade, success.replace("4088", "4089")],
                      [upgrade, success.replace("1025 1100", "3006 3100")],
                      [upgrade, success.replace("1025 1100", "1003 1004")],
                      [upgrade, success.replace("HTTP/2.0", "HTTP/1.1")]):
            with self.assertRaises(Invalid):
                protocols(wrong, "HTTP/2.0", workflows, 1000, 181000)

    def test_clock_is_bracketed_on_both_sides_and_both_jvms(self):
        host, k6 = {}, {}
        for phase in ("before", "after"):
            host[phase] = {"order": [(1, 11, 1)], "app": [(1, 11, 1)], "location": [(1, 11, 1)]}
            for role in ("app", "location"):
                k6[phase, role] = [(1000, 1000, 1001)]
        self.assertEqual(len(clock_bound(host, k6)), 4)
        k6["after", "location"] = [(1000, 1010, 1001)]
        with self.assertRaises(Invalid):
            clock_bound(host, k6)

    def test_cpu_interpolation_and_zero_reset_restart_gap_guards(self):
        records = [sample(1, 0), sample(1001, 100), sample(2001, 300)]
        costs = cpu(records, 501, 1501, "main")
        self.assertEqual((costs["lowerNs"], costs["cpuNs"], costs["upperNs"]), (0, 150, 300))
        for broken in [dict(records[2], cpu_ns=90), dict(records[2], boot="restart"),
                       dict(records[2], ms=4000), dict(records[2], pool="")]:
            with self.assertRaises(Invalid):
                cpu([*records[:2], broken], 501, 1501, "main")
        with self.assertRaises(Invalid):
            cpu([sample(1, 0), sample(1001, 0)], 501, 701, "main")

    def test_split_request_log_rejects_duplicate_and_missing_end(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "trace.log"
            summary = {"runId": RUN, "iterations": 1, "statusCounts": {"202": 1}}
            start = f"ATLAS_START,1000\nATLAS_BEGIN,{OID},{KEY},1,1005\n"
            end = f"ATLAS_END,{OID},1,1015,202,wf,ok\n"
            path.write_text(start + end)
            self.assertEqual(trace(path, summary)[1][OID]["start"], 1005)
            for text in (start, start + end + end, start + end.replace("1015", "999")):
                path.write_text(text)
                with self.assertRaises(Invalid):
                    trace(path, summary)

    def test_drop_boundary_and_incomplete_worker_telemetry(self):
        base = {"dropFraction": .0009, "k6CpuMean": 59, "k6CpuMax": 80, "halfDrift": .049, "censored": 0,
                    "completed": 120, "rate": 25, "submitP99": 100, "pollFailures": 0, "maxReview": 0, "states": {}}
        self.assertFalse(stable(base))
        for changes in ({"dropFraction": .001}, {"halfDrift": .05}, {"completed": 0},
                        {"k6CpuMax": 81}, {"censored": 1}, {"pollFailures": 1}, {"maxReview": 1}):
            self.assertTrue(stable(dict(base, **changes)))
        with self.assertRaises(Invalid):
            capture_worker('atlas_order_inventory_needs_review{stage="reservation"} 0')

    def test_collector_control_blocks_large_changes_in_either_direction(self):
        off = {"arm": "A", "runId": RUN, "completed": 999, "offered": 1000, "submitP99": 100, "samples": False, "dropped": 0}
        on = dict(off, samples=True, unstable=[])
        self.assertFalse(collector_impact(off, on)["materialDifference"])
        for changes in ({"submitP99": 115}, {"submitP99": 80}, {"completed": 993}, {"unstable": ["drift"]}):
            self.assertTrue(collector_impact(off, dict(on, **changes))["materialDifference"])
        with self.assertRaises(Invalid):
            collector_impact(on, off)

    def test_comparison_requires_balanced_stable_pairs_and_preserves_guard_failures(self):
        aa = [(arm("A", 10), arm("A", 10.1))] * 3
        pairs = [(arm("A", 10), arm("B", 8)), (arm("B", 8), arm("A", 10))] * 5
        result = compare(pairs, aa, 1333)
        self.assertEqual(result["decision"], "review-only")
        self.assertAlmostEqual(result["bootstrap95"][0], .20)
        self.assertEqual(schedule(1333, 10).count("BA"), 5)
        pairs[3][0]["p99"] = 60  # shared test fixtures deliberately breach the guard five times
        self.assertEqual(compare(pairs, aa, 1333)["decision"], "inconclusive")
        for bad in (pairs[:8], [pairs[0]] * 10, [(arm("A", None), arm("B", 7))] * 10):
            with self.assertRaises(Invalid):
                compare(bad, aa, 1333)


if __name__ == "__main__":
    unittest.main()
