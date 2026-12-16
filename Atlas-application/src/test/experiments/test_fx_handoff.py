"""실측과 혼동하지 않는 판정기 합성 입력. 앱·컨테이너 없이 실행한다."""
import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest

import fx_handoff as fx


class ReportTest(unittest.TestCase):
    def setUp(self):
        parent = fx.LOCAL / "tmp/issue-1344"
        parent.mkdir(parents=True, exist_ok=True)
        tmp = tempfile.TemporaryDirectory(dir=parent)
        self.addCleanup(tmp.cleanup)
        self.out = Path(tmp.name)
        spec = dict(seed=fx.SEED, pairs=6, shas={"base": fx.BASE, "candidate": "test-input"}, fixture={"x": "y"})
        fx.write(self.out / "experiment.json", spec)
        for pair in range(1, 7):
            for arm in fx.order(pair):
                folder = self.out / f"{pair:02d}-{arm}"
                folder.mkdir()
                fx.write(folder / "manifest.json", dict(arm=arm, pair=pair, seed=fx.SEED, sha=spec["shas"][arm],
                                                       fixture=spec["fixture"], jdk="synthetic", docker="none"))
                errors = {"expired_lookup": 1} if arm == "base" else {}
                fx.write(folder / "decision.json", dict(arm=arm, seed=fx.SEED, counts=dict.fromkeys(fx.CLAIMS, 1),
                                                       violations=errors, status="violation" if errors else "pass"))
                (folder / "junit.xml").write_text('<testsuite tests="1" skipped="0" failures="0" errors="0"/>')
                (folder / "events.jsonl").write_text("".join(
                    json.dumps(dict(event="begin", case=f"F{i:02d}", arm=arm)) + "\n" for i in range(1, 13)))
                (folder / "snapshots.csv").write_text("committed_at\nsynthetic\n")
                samples = "".join(f"1,{stage},100\n" for stage in (
                    "lookup", "delegate", "shared_read", "shared_write", "attempt_lock", "flush"))
                (folder / "calls.csv").write_text("node,operation,elapsed_ns\n" + samples
                        + "1,local,100\n2,local,100\n" * 512 + "1,batch,1\n" * 16)

    def result(self):
        with contextlib.redirect_stdout(io.StringIO()) as output:
            status = fx.report(self.out)
        return status, json.loads(output.getvalue())

    def test_requires_paired_samples_and_uses_nearest_rank(self):
        self.assertEqual(fx.distribution([100, 0, 25, 5])["p95"], 100)
        self.assertEqual(fx.order(1), tuple(reversed(fx.order(2))))
        code, result = self.result()
        self.assertEqual((code, result["status"]), (0, "eligible"))
        self.assertEqual(result["delta_ns"]["n"], 6)

    def test_rejects_zero_denominator_or_missing_observation(self):
        path = self.out / "01-candidate/decision.json"
        data = fx.read(path)
        data["counts"]["expired_snapshot"] = 0
        path.write_text(json.dumps(data))
        (self.out / "02-base/events.jsonl").write_text("")
        code, result = self.result()
        self.assertEqual(code, 1)
        self.assertEqual(set(result["invalid"]), {"1", "2"})

    def test_five_pairs_above_the_latency_budget_put_adoption_on_hold(self):
        for pair in range(1, 6):
            path = self.out / f"{pair:02d}-candidate/calls.csv"
            path.write_text(path.read_text().replace("local,100", "local,111"))
        code, result = self.result()
        self.assertEqual(code, 1)
        self.assertEqual(result["invalid"], {})
        self.assertIn("10%", result["reasons"][0])

    def test_never_discards_a_candidate_violation_as_an_invalid_pair(self):
        folder = self.out / "03-candidate"
        decision = fx.read(folder / "decision.json")
        decision.update(status="violation", violations={"forbidden_order": 1})
        (folder / "decision.json").write_text(json.dumps(decision))
        (folder / "junit.xml").write_text('<testsuite tests="1" skipped="0" failures="1" errors="0"/>')
        code, result = self.result()
        self.assertEqual(code, 1)
        self.assertEqual(result["invalid"], {})
        self.assertIn("forbidden_order", result["reasons"][0])


if __name__ == "__main__":
    unittest.main()
