#!/usr/bin/env python3
"""capacity-model.py의 산식 회귀 테스트. 외부 의존성 0건."""

import importlib.util
import math
import pathlib
import unittest

PATH = pathlib.Path(__file__).with_name("capacity-model.py")
spec = importlib.util.spec_from_file_location("capacity_model", PATH)
model = importlib.util.module_from_spec(spec)
assert spec.loader is not None
spec.loader.exec_module(model)


class CapacityModelTest(unittest.TestCase):
    def test_little_law_uses_p95_seconds(self):
        self.assertAlmostEqual(model.little_concurrency(30, 11_013.9), 330.417, places=3)
        self.assertAlmostEqual(model.little_concurrency(30, 16.3), 0.489, places=3)

    def test_cache_hit_reduces_db_qps(self):
        self.assertAlmostEqual(model.cache_db_qps(30, 0.841), 4.77, places=3)
        self.assertAlmostEqual(model.cache_db_qps(30, 0), 30.0, places=3)
        self.assertAlmostEqual(model.cache_db_qps(30, 1), 0.0, places=3)

    def test_pool_uses_safety_and_ceiling(self):
        self.assertEqual(model.required_pool(4.77, 16.3, 1.3), 1)
        self.assertEqual(model.required_pool(30, 100, 1.3), 4)
        with self.assertRaises(ValueError):
            model.required_pool(1, 0, 1.3)

    def test_redis_ops_count_version_and_miss_path(self):
        self.assertAlmostEqual(model.redis_ops(30, 0.841, 2, 4), 99.54, places=3)
        self.assertAlmostEqual(model.redis_ops(30, 0, 2, 4), 150.0, places=3)

    def test_instances_require_positive_capacity(self):
        self.assertEqual(model.required_instances(30, 10, 1.3), 4)
        with self.assertRaises(ValueError):
            model.required_instances(30, 0, 1.3)

    def test_kafka_partitions_use_bytes(self):
        self.assertEqual(model.kafka_partitions(100, 1000, 40_000), 3)
        with self.assertRaises(ValueError):
            model.kafka_partitions(100, 1000, 0)

    def test_compute_keeps_unknowns_null(self):
        result = model.compute(model.CapacityInput(offered_rps=30, p95_ms=16.3))
        self.assertIsNone(result.db_qps)
        self.assertIsNone(result.required_pool)
        self.assertIsNone(result.required_partitions)
        self.assertAlmostEqual(result.little_concurrency, 0.489, places=3)

    def test_compute_rejects_invalid_hit_ratio(self):
        with self.assertRaises(ValueError):
            model.compute(model.CapacityInput(offered_rps=30, p95_ms=16.3, hit_ratio=1.1))

    def test_required_pool_result_is_finite(self):
        result = model.compute(model.CapacityInput(
            offered_rps=30, p95_ms=16.3, hit_ratio=0.841, db_latency_ms=100))
        self.assertEqual(result.required_pool, 1)
        self.assertTrue(math.isfinite(result.redis_ops_per_s))


if __name__ == "__main__":
    unittest.main()
