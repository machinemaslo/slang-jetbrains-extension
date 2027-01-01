import json
from importlib.util import find_spec
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from . import engine
from .registry import DEFAULT, SUITES, Suite, WORKFLOWS, plan
from .selection import affected


class VerificationTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.ok = Suite(("python", "-c", "print('ok')"))

    def test_inventory(self):
        self.assertEqual(set(plan(SUITES)), set(SUITES))
        self.assertEqual(plan(DEFAULT), list(DEFAULT))
        for jobs in WORKFLOWS.values():
            for checks in jobs.values():
                if isinstance(checks, list):
                    self.assertTrue(set(checks) <= SUITES.keys())
        self.assertEqual(plan(["msbuild", "mcp", "plugin"]), ["plugin", "msbuild", "mcp"])

    def test_invalid_graph(self):
        with self.assertRaisesRegex(ValueError, "unknown"):
            plan(["unknown"])
        with self.assertRaisesRegex(ValueError, "cycle"):
            plan(["a"], {"a": Suite((), needs=("b",)), "b": Suite((), needs=("a",))})

    def test_impact_preview(self):
        for paths in ([], ["unknown.md"], ["README.md", "vcpkg.json"], ["dev/verification/cuda.lock"]):
            self.assertEqual(set(affected(paths)), set(SUITES))
        self.assertEqual(list(affected(["README.md"])), ["engine"])
        self.assertIn("runtime.nvcc", affected(["dev/targets/cuda/guarded.slang"]))
        capture = affected(["dev/renderdoc/run.py"])
        self.assertEqual(capture["capture"], "required dependency")
        self.assertLess(list(capture).index("capture"), list(capture).index("renderdoc"))

    @unittest.skipUnless(find_spec("yaml"), "workflow inventory comparison requires PyYAML")
    def test_workflow_ownership(self):
        import yaml

        files = {p.name: p for p in (engine.ROOT / ".github/workflows").glob("*.y*ml")}
        self.assertEqual(files.keys(), WORKFLOWS.keys())
        for name, path in files.items():
            jobs = yaml.safe_load(path.read_text(encoding="utf-8"))["jobs"]
            self.assertEqual(jobs.keys(), WORKFLOWS[name].keys())

    def test_skips_are_visible(self):
        log = self.root / "test.log"
        log.write_bytes(b"Ran 10 tests in 0.20s\r\n\r\nOK (skipped=3)\r\n")
        self.assertEqual(engine.test_counts(log), {"tests": 10, "skipped": 3})

    def test_capability_blocks_dependents_only(self):
        suites = {"a": Suite((), requires=("missing",)), "b": Suite((), needs=("a",)), "c": self.ok}
        result = engine.run(["b", "c"], {}, self.root, suites)
        self.assertEqual(result["status"], "unavailable")
        self.assertEqual([r["status"] for r in result["results"].values()], ["unavailable", "blocked", "passed"])
        self.assertEqual(result, json.loads((self.root / "results.json").read_text()))
        self.assertIn("requires: missing", (self.root / "summary.md").read_text(encoding="utf-8"))

    def test_timeout_and_failure(self):
        suites = {"slow": Suite(("python", "-c", "import time; time.sleep(30)"), timeout=1),
                  "fail": Suite(("python", "-c", "raise SystemExit(3)"))}
        result = engine.run(suites, {}, self.root, suites)
        self.assertEqual(result["status"], "failed")
        self.assertEqual(result["results"]["slow"]["status"], "inconclusive")
        self.assertEqual(result["results"]["fail"]["reason"], "exit 3")
        self.assertEqual(result["firstProblem"], "slow")
        self.assertIn("python -m dev.verification run slow", (self.root / "report.html").read_text())

    def test_cancel_does_not_leave_previous_success(self):
        suites = {"a": self.ok, "b": self.ok}
        engine.run(["a"], {}, self.root, suites)
        with patch.object(engine, "execute", side_effect=KeyboardInterrupt):
            result = engine.run(suites, {}, self.root, suites)
        self.assertEqual(list(result["results"]), ["a"])
        self.assertEqual(json.loads((self.root / "results.json").read_text())["status"], "cancelled")
        self.assertEqual(json.loads((self.root / "coverage.json").read_text()), {"a": "cancelled", "b": "not run"})
