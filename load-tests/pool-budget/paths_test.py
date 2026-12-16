"""공용 ATLAS_LOCAL 규약과 격리 경로의 승인 조건을 검증한다."""

import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from orchestrate import HERE, ROOT, artifact_paths


class PoolBudgetPathsTest(unittest.TestCase):
    def setUp(self):
        sandbox = tempfile.TemporaryDirectory()
        self.addCleanup(sandbox.cleanup)
        self.home = Path(sandbox.name).resolve()
        self.local = self.home / "artifact-root"
        self.out = self.local / "out" / "issue-1336" / "run-001"

    def resolved_roots(self, override=None):
        env = {k: v for k, v in os.environ.items() if k != "ATLAS_LOCAL"}
        if override is not None:
            env["ATLAS_LOCAL"] = str(override)
        local = subprocess.check_output(
            [sys.executable, "-B", "-c", "from orchestrate import local_path; print(local_path())"],
            cwd=HERE, env=env, text=True,
        ).strip()
        shell = subprocess.check_output(
            ["bash", "-c", 'source load-tests/lib/atlas-local.sh && printf "%s" "$ATLAS_LOCAL"'],
            cwd=ROOT, env=env, text=True,
        )
        return Path(local), Path(shell)

    def test_default_uses_shared_git_root(self):
        common = Path(subprocess.check_output(
            ["git", "rev-parse", "--path-format=absolute", "--git-common-dir"],
            cwd=ROOT, text=True,
        ).strip())
        self.assertEqual(self.resolved_roots(), (common.parent / ".local",) * 2)

    def test_explicit_override_is_shared_by_runner_and_artifact_paths(self):
        self.assertEqual(self.resolved_roots(self.local), (self.local, self.local))
        self.assertEqual(artifact_paths(self.out, self.local, self.home),
                         (self.out, self.local / "tmp" / "issue-1336"))

    def test_rejects_escape_and_existing_destination(self):
        self.assertRaises(RuntimeError, artifact_paths, self.out.parent.parent / "stray", self.local, self.home)
        self.assertRaises(RuntimeError, artifact_paths, self.out.parent / ".." / "elsewhere", self.local, self.home)
        self.assertRaises(RuntimeError, artifact_paths, self.out, self.home.parent, self.home)
        self.out.mkdir(parents=True)
        self.assertRaises(RuntimeError, artifact_paths, self.out, self.local, self.home)

    def test_rejects_symlinked_output_and_scratch(self):
        self.local.mkdir()
        sibling = self.home / "unrelated"
        sibling.mkdir()
        output_root = self.local / "out"
        output_root.symlink_to(sibling, target_is_directory=True)
        self.assertRaises(RuntimeError, artifact_paths, self.out, self.local, self.home)
        output_root.unlink()
        scratch_root = self.local / "tmp"
        scratch_root.symlink_to(sibling, target_is_directory=True)
        self.assertRaises(RuntimeError, artifact_paths, self.out, self.local, self.home)


if __name__ == "__main__":
    unittest.main()
