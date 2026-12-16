"""Synthetic parser contracts; no Docker, Gradle or payment traffic."""
import csv
import datetime as dt
from pathlib import Path
import tempfile
import unittest

import billing_isolation as bi


class BillingEvidenceTest(unittest.TestCase):
    def test_nearest_rank_and_balanced_crossover(self):
        self.assertEqual(bi.ranks(range(1, 26)), dict(p50=13, p95=24, p99=25, max=25))
        orders = bi.sequence(8, 20261216)
        self.assertEqual(orders, bi.sequence(8, 20261216))
        for column in zip(*orders):
            self.assertEqual(sorted(column), sorted(bi.ARMS * 2))
        with self.assertRaises(ValueError):
            bi.sequence(4, 1)

    def test_one_bad_pair_or_a_missing_arm_cannot_be_averaged_away(self):
        def block(values):
            return bi.paired([dict(arm=name, latency_ms={"p95": value}, billing_during_poll=True,
                                   invalid=[], failures=[], resources=[25, 18])
                              for name, value in zip(bi.ARMS, values)])

        good = block([1000, 21000, 1200, 2100])
        self.assertEqual(good["difference_ms"], 19100)
        self.assertEqual(bi.summarize([good] * 5, 5)["verdict"], "supported")
        self.assertEqual(bi.summarize([good] * 4, 5)["verdict"], "incomplete-or-mixed")
        self.assertEqual(block([1000, 2500, 1000, 1100])["verdict"], "inconclusive")
        bad = block([1000, 21000, 1000, 7000])
        self.assertEqual(bi.summarize([good] * 7 + [bad], 8)["verdict"], "not-protected")
        self.assertEqual(block([1000, 21000, 1000])["verdict"], "invalid")
        self.assertEqual(block([21000, 32000, 1000, 2000])["verdict"], "slow-baseline")
        failed = dict(bad, failures=["invoice-state"])
        self.assertEqual(bi.summarize([good] * 5 + [failed], 6)["verdict"], "unsafe")

    def test_skipped_only_and_wrong_xml_cannot_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / bi.XML
            file.write_text(f'<testsuite name="{bi.CLASS}" tests="1"><testcase><skipped/></testcase></testsuite>')
            with self.assertRaises(ValueError):
                bi.xml_state(file)
            file.write_text('<testsuite name="different" tests="1"><testcase/></testsuite>')
            with self.assertRaises(ValueError):
                bi.xml_state(file)

    def test_evidence_is_recomputed_not_inferred_from_green_junit(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.fixture(folder)
            result = bi.assess(folder, "B1", "synthetic")
            self.assertEqual(result["invalid"], [])
            self.assertEqual(result["failures"], [])
            self.assertEqual(result["latency_ms"]["p95"], 1100)
            self.assertTrue(result["billing_during_poll"])
            rows = bi.load_rows(folder / "billing.csv")
            rows[0].update(total="0", by_cutoff="0", model="", commit="", seen="")
            self.save(folder, "billing.csv", rows)
            lost = bi.assess(folder, "B1", "synthetic")
            self.assertIn("missing-invoice", lost["failures"])
            self.assertNotIn("latency_ms", lost)
            rows = bi.load_rows(folder / "timeline.csv")
            rows[4]["elapsed_ns"] = "35000"
            self.save(folder, "timeline.csv", rows)
            self.assertIn("delay-not-observed", bi.assess(folder, "B1", "synthetic")["invalid"])
            self.assertIn("wrong-source-or-arm", bi.assess(folder, "B1", "other-sha")["invalid"])

    def test_late_commit_cannot_erase_cutoff_and_clock_reversal_is_invalid(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.fixture(folder)
            rows = bi.load_rows(folder / "billing.csv")
            rows[0].update(commit=self.when(85), seen=self.when(85.2), by_cutoff="0")
            rows[1].update(seen=self.when(3.9))
            self.save(folder, "billing.csv", rows)
            result = bi.assess(folder, "B1", "synthetic")
            self.assertIn("late-invoice", result["failures"])
            self.assertIn("clock-reversal", result["invalid"])
            self.assertEqual((result["by_cutoff"], result["eventual"]), (24, 25))

    def test_corrupt_time_series_and_transient_money_state_are_not_discarded(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.fixture(folder)
            rows = bi.load_rows(folder / "pools.csv")
            rows[10]["inventory_errors"] = "1"
            self.save(folder, "pools.csv", [rows[0], rows[10], rows[-1]])
            result = bi.assess(folder, "B1", "synthetic")
            self.assertIn("incomplete-sampling", result["invalid"])
            self.assertIn("money-or-inventory", result["failures"])
            self.assertEqual(bi.paired([result])["verdict"], "unsafe")

    @staticmethod
    def when(seconds):
        value = dt.datetime(2026, 12, 16) + dt.timedelta(seconds=seconds)
        return value.isoformat(timespec="microseconds") + "Z"

    @staticmethod
    def save(folder, filename, rows):
        with (folder / filename).open("w", newline="") as stream:
            writer = csv.DictWriter(stream, fieldnames=rows[0].keys())
            writer.writeheader()
            writer.writerows(rows)

    def fixture(self, folder):
        t = self.when
        (folder / bi.XML).write_text(f'<testsuite name="{bi.CLASS}" tests="1"><testcase/></testsuite>')
        (folder / "scheduler.log").write_text("")
        (folder / "gradle.log").write_text("BUILD SUCCESSFUL in 1m")
        bi.write_json(folder / "launch.json", dict(sha="synthetic", arm="B1", returncode=0))
        bi.write_json(folder / "manifest.json", dict(
            condition="B1", arm="separate", automatic=False, subscriptions=25, registered=8, billing_s=10,
            recovery_s=1, hikari_max=10, connection_timeout_ms=500, delay_ms=3000, clock_before_us=100,
            clock_after_us=100, java="25", postgres="18.6", cpu=2, heap_max_bytes=2048,
            scheduler_warnings=0, control_errors=0, captures=0, extra_posts=0, journals=0,
            attempts_including_warmup=9, invoices_including_warmup=26, failures=[], invalid=[],
            start=t(0), due=t(3), cutoff=t(84), recovery_finish=t(24.2), relative_cutoff=t(84.2)))
        self.save(folder, "billing.csv", [dict(
            subscription_id=i, period_start=t(3 - 30 * 86400), due=t(3), total=1, by_cutoff=1, by_relative=1,
            model=t(4.01), commit=t(4.1), seen=t(4.22), expected_amount_won=78000, amount_won=78000, correct="true") for i in range(25)])
        self.save(folder, "recovery.csv", [dict(
            attempt_id=i, job="COMPLETED", stage="APPLY", payment="VOIDED", checkout="FAILED", order_state="FAILED",
            available=1, reserved=0, claimed=0, journals=0, correct="true", gets=1,
            by_cutoff="true", by_relative="true", commit=t(24.1)) for i in range(8)])
        self.save(folder, "pools.csv", [dict(at=t(when), active=1, pending=0, db_locks=0, oldest_ms=0,
                                        provider_oldest_ms=0, apply_oldest_ms=0, billing_threads=1,
                                        recovery_threads=1, resumed=resumed, gc_ms=0, timeouts=0,
                                        poll_failures=0, recovery_ms=resumed, acquire_ms=resumed, claim_ms=resumed,
                                        captures=0, journals=0, inventory_errors=0, mono_ns=int((when+2)*1e9))
                                        for when in (i / 5 for i in range(-5, 426))
                                        for resumed in [1 if when < 0 else 9]])
        r, b = "atlas-payment-recovery-1", "atlas-subscription-billing-1"

        def event(stage, tick, start, end, thread=r, outcome="ok"):
            return dict(stage=stage, tick=tick, start=t(start), planned=t(start), finish=t(end), thread=thread,
                        outcome=outcome, mono_ns=round((start+2) * 1_000_000_000),
                        elapsed_ns=round((end - start) * 1_000_000_000), queue=0)

        events = [event("reference", 1, 4, 4), event("reference", 2, 14, 14),
                  event("recovery", 1, 0, 24.2, r, "returned"), event("billing", 1, 4, 4.12, b, "returned")]
        events += [event("lookup", i + 1, i * 3, (i + 1) * 3) for i in range(8)]
        events += [event("acquire", 0, 0, 0.001), event("acquire", 0, 4, 4.001, b)]
        events += [event("recovery", 2, 25.2, 25.21, r, "returned"),
                   event("billing", 2, 14.12, 14.13, b, "returned")]
        self.save(folder, "timeline.csv", events)


if __name__ == "__main__":
    unittest.main()
