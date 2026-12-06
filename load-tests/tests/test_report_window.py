import importlib.util
import tempfile
import unittest
from pathlib import Path

SPEC = importlib.util.spec_from_file_location(
        "report", Path(__file__).resolve().parents[1] / "hot-sku-coordinator-report.py")
REPORT = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(REPORT)


class ReportWindowTest(unittest.TestCase):
    def test_docker_cpu_excludes_samples_outside_window(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "docker-stats.log"
            path.write_text("100 p-app-1 10%\n200 p-app-1 20%\n300 p-app-1 30%\n")
            self.assertEqual(REPORT.docker_cpu(path, (150.0, 250.0)), {"p-app-1": [20.0]})

    def test_app_cpu_summary_sums_replicas_inside_window(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "docker-stats.log"
            path.write_text("100 p-app-1 10%\n100 p-app-2 20%\n200 p-app-1 30%\n200 p-app-2 40%\n")
            cpu, replicas = REPORT.app_cpu_summary(path, (150.0, 250.0))
            self.assertEqual(replicas, 2)
            self.assertEqual(cpu["max"], 70.0)
            self.assertEqual(cpu["avg"], 70.0)
            self.assertEqual(cpu["n"], 1)
            self.assertEqual(cpu["samples_complete"], 1)

    def test_app_cpu_summary_skips_timestamps_missing_a_replica(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "docker-stats.log"
            path.write_text("100 p-app-1 10%\n100 p-app-2 20%\n200 p-app-1 30%\n")
            cpu, replicas = REPORT.app_cpu_summary(path, (50.0, 250.0), 2)
            self.assertEqual(replicas, 2)
            self.assertEqual(cpu["max"], 30.0)
            self.assertEqual(cpu["samples_complete"], 1)
            self.assertEqual(cpu["samples_total"], 2)

    def test_series_excludes_samples_outside_window(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "actuator.log"
            path.write_text("100 hikaricp_connections_pending 1\n200 hikaricp_connections_pending 2\n300 hikaricp_connections_pending 3\n")
            self.assertEqual(REPORT.series(path, "hikaricp_connections_pending", (150.0, 250.0)), [2.0])
