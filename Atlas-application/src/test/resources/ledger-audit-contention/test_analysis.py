"""EXP-228 판정기의 경계·누락·쌍별 재표집 회귀 시험."""
import csv
import hashlib
import json
import random
import tempfile
import unittest
from pathlib import Path

import analysis as audit


class LedgerAuditAnalysisTest(unittest.TestCase):
    def test_manual_vectors_include_cross_detections_and_zeros(self):
        vectors = audit.vector_oracle()
        self.assertEqual(20 * 18, sum(map(len, vectors.values())))
        self.assertEqual(2, vectors["SELLER_UNBALANCED"]["SELLER_UNBALANCED"])
        self.assertEqual(1, vectors["ORDER_ITEM_REFUND_QUANTITY_EXCEEDS"]["ORDER_REFUND_AMOUNT_RESIDUE"])
        self.assertEqual(0, vectors["committed"]["JOURNAL_UNBALANCED"])

    def test_malformed_fixture_is_not_a_vector(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "vectors.json"
            for field, value in (("check", " "), ("violations", True), ("violations", -1),
                                 ("violations", 2**63), ("reason", "")):
                with self.subTest(field=field, value=value):
                    fixture = audit.load(audit.ORACLE)
                    fixture["clean"][0][field] = value
                    path.write_text(json.dumps(fixture))
                    with self.assertRaises(ValueError):
                        audit.vector_oracle(path)

    def test_duplicate_json_keys_cannot_replace_first_observation(self):
        with self.assertRaises(ValueError):
            audit.decode('{"round":1,"round":2}')

    def test_weighted_nearest_rank_matches_explicit_resampling(self):
        groups = [[1, 5, 6, 12], [1, 3, 5, 99], [3, 4] * 100]
        sample = audit.PairSample(groups)
        rng = random.Random(13430001)
        for _ in range(100):
            weights = [(i, rng.randrange(1, 8)) for i in range(len(groups))]
            expanded = [x for i, count in weights for x in groups[i] * count]
            self.assertEqual(audit.quantile(expanded, .99), sample.p99(weights))
        self.assertEqual(95, audit.quantile(range(1, 101), .95))

    def test_no_claim_on_tiny_samples_or_non_overlapping_workers(self):
        groups = [[1]] * 6
        self.assertEqual("불충분", audit.compare(groups, groups, 13430001)[0])
        first = dict(node=0, start=0, end=3, zero=0, failed=False, vector={}, queries=[{"start": 1}])
        later = dict(node=1, start=4, end=7, zero=0, failed=False, vector={}, queries=[{"start": 5}])
        with self.assertRaises(ValueError):
            audit.overlap([first, later], 2)
        with self.assertRaises(ValueError):
            audit.overlap([first, first], 2)

    def test_counterbalanced_pairs_are_reproducible(self):
        groups = [[100] * 200 for _ in range(6)]
        for percent, expected in [(9, "통과 후보"), (10, "통과 후보"), (11, "간섭")]:
            higher = [[100 + percent] * 200 for _ in groups]
            self.assertEqual(expected, audit.compare(groups, higher, 13430001)[0])
        mixed = [[x] * 200 for x in (100, 100, 100, 100, 100, 111)]
        result = audit.compare(groups, mixed, 13430001, rounds=200)
        self.assertEqual(result, audit.compare(groups, mixed, 13430001, rounds=200))
        self.assertEqual("불확실", result[0])

    def test_smoke_must_have_all_rows_and_both_commit_boundaries(self):
        oracle = audit.vector_oracle()
        with tempfile.TemporaryDirectory() as root:
            smoke = Path(root) / "smoke"
            smoke.mkdir()
            record = dict(name="smoke", warm=0, jobs=2, verified=True, count=1,
                          dataset={"inputDigest": "input"}, cutoff=100, zero=0)
            info = dict(seed=13430001, sha="test", complete=True, runs=[record], mode="smoke",
                        oracle=hashlib.sha256(audit.ORACLE.read_bytes()).hexdigest())
            (smoke / "manifest.json").write_text(json.dumps(info))
            (smoke / "inputs.sha256").write_text("input  smoke\n")
            rows = []
            with (smoke / "vectors.csv").open("w", newline="") as handle:
                writer = csv.writer(handle)
                writer.writerow(["run", "node", "round", "check", "violations"])
                for i in range(1, 6):
                    values = oracle["committed" if i > 3 else "clean"]
                    for name, count in values.items():
                        writer.writerow(["smoke", 0, i, name, count])
                    queries = [dict(ordinal=j, start=j, end=j + 1, state="00000") for j in range(1, 19)]
                    rows.append(json.dumps(dict(run="smoke", node=0, round=i, vector=values, queries=queries,
                                                type="audit", failed=False, stable=True, generation=i, start=0, end=20, zero=0, acquire=1, last=1)))
            (smoke / "audit.jsonl").write_text("\n".join(rows))
            jobs = [json.dumps(dict(run="smoke", seq=i, node=0, kind=kind, due=1, admitted=2, start=3,
                                    commit=4, response=5, error="", commits=1, zero=0))
                    for i, kind in enumerate(audit.KINDS)]
            transactions = smoke / "transactions.jsonl"
            transactions.write_text("\n".join(jobs))
            audit.analyze(Path(root), 13430001)
            self.assertTrue((smoke / "timeline.svg").is_file())
            for missing in (jobs[0], jobs[0] + "\n" + jobs[0]):
                transactions.write_text(missing)
                with self.assertRaises(ValueError):
                    audit.analyze(Path(root), 13430001)
                self.assertIn("보류", (smoke / "decision.md").read_text())


if __name__ == "__main__":
    unittest.main()
