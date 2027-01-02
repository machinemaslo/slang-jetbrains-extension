import hashlib
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from . import engine
from .catalog import HARNESS, SUITES, Suite, plan
from .selection import affected
from .policy import PRE_MERGE, local_suites
from . import coverage
from .evidence import benchmark_samples, inspect


class VerificationTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.ok = Suite(("python", "-c", "print('ok')"))

    def test_inventory(self):
        self.assertNotIn("gpuSoakTest", SUITES["stability"].command)
        self.assertNotIn("gpuSoakTest", SUITES)
        coverage.check_registry()
        self.assertEqual(len(coverage.TARGETS), 33)
        self.assertEqual(len(coverage.OUTPUTS), 16)
        for name, (platform, *checks) in coverage.OUTPUTS.items():
            self.assertTrue(checks)
            self.assertIn("artifact", coverage.contracts(platform)[name])
            self.assertIn("plugin", local_suites(platform))
            self.assertTrue(coverage.focused(name, platform))
        with self.assertRaisesRegex(ValueError, "requires"):
            coverage.focused("metal", "linux")
        self.assertIn("output-tools", coverage.focused("cuda", "linux"))
        self.assertNotIn("backend.replay", local_suites("linux"))
        self.assertEqual(set(plan(SUITES)), set(SUITES))
        self.assertEqual(plan(HARNESS), list(HARNESS))
        for check in PRE_MERGE.values():
            self.assertTrue(set(check.suites) <= SUITES.keys())
        self.assertEqual(plan(["software-ide", "stability"]), ["software", "software-ide", "stability"])
        self.assertEqual(plan(["msbuild", "mcp", "plugin"]), ["plugin", "msbuild", "mcp"])

    def test_benchmark_recomputes_percentiles_and_requires_all_workloads(self):
        text = "Validation tiny.edit.total n=3 p50=3 p95=9 p99=9 max=9 raw=9,2,3\n"
        timings = benchmark_samples(text)
        self.assertEqual(timings, {"tiny.edit.total": [3, 3, 9, 9, 9]})
        with self.assertRaisesRegex(ValueError, "incomplete"):
            coverage.validate_row("validation-benchmark", "linux", {"timings": timings})
        for target in ("spirv", "wgsl"):
            for case in ("edit", "hit"):
                samples = dict.fromkeys(coverage.REQUIRED_METRICS, [3, 3, 9, 9, 9])
                del samples[f"compute.{target}.{case}.total"]
                with self.assertRaisesRegex(ValueError, "incomplete"):
                    coverage.validate_row("validation-benchmark", "linux", {"timings": samples})
        for changed in (text + text, text.replace("p50=3", "p50=2"), text.replace("n=3", "n=4")):
            with self.assertRaises(ValueError):
                benchmark_samples(changed)

    def test_invalid_graph(self):
        with self.assertRaisesRegex(ValueError, "unknown"):
            plan(["unknown"])
        with self.assertRaisesRegex(ValueError, "cycle"):
            plan(["a"], {"a": Suite((), needs=("b",)), "b": Suite((), needs=("a",))})

    def test_native_controls_are_required_even_with_a_complete_inventory(self):
        common = self.root / "common"
        common.mkdir()
        targets = {}
        probes = {"common": {"platform": "linux", "githubSha": "revision", "targets": targets}}
        for name, checks in coverage.contracts("linux").items():
            target = targets[name] = {"noCodegen": {"status": "passed"}}
            if name in coverage.REJECTIONS:
                target["noCodegen"] = {"status": "failed", "exitCode": 255}
                (common / f"{name}.frontend.log").write_text(f"error[{checks[0]}]: expected diagnostic")
            for check in checks[1:]:
                record = probes if "." in check else target
                for key in check.split("."):
                    record = record.setdefault(key, {})
                record["status"] = "passed"

        def verify():
            (self.root / "manifest.json").write_text(json.dumps({"platform": "linux", "probes": probes}))
            return coverage.native(self.root, "linux", "revision")

        self.assertEqual(verify(), coverage.contracts("linux"))
        with patch.dict(probes["common"], githubSha="previous"), self.assertRaises(ValueError):
            verify()
        with patch.dict(targets, unknown={}), self.assertRaises(ValueError):
            verify()
        with patch.dict(targets["cpp"]["artifact"], status="skipped"), self.assertRaises(ValueError):
            verify()
        with patch.dict(targets["torch"]["noCodegen"], exitCode=1), self.assertRaises(ValueError):
            verify()
        (common / "c.frontend.log").write_text("error[E52009]: wrong error")
        with self.assertRaisesRegex(ValueError, "E36107"):
            verify()

    def test_new_production_target_requires_contract(self):
        with patch.object(coverage, "TARGETS", coverage.TARGETS[:-1]), self.assertRaisesRegex(ValueError, "ShaderOutput"):
            coverage.check_registry()
        with patch.dict(coverage.OUTPUTS, cuda=("other", "validation")), self.assertRaisesRegex(ValueError, "ShaderOutput"):
            coverage.check_registry()

    def test_impact_preview(self):
        for paths in ([], ["unknown.md"], ["README.md", "vcpkg.json"], ["dev/verification/cuda.lock"]):
            self.assertEqual(set(affected(paths)), set(SUITES))
        self.assertEqual(list(affected(["README.md"])), ["engine"])
        self.assertIn("sdk", affected(["dev/targets/cuda/guarded.slang"]))
        capture = affected(["dev/renderdoc/run.py"])
        self.assertEqual(capture["capture"], "required dependency")
        self.assertLess(list(capture).index("capture"), list(capture).index("renderdoc"))

    def test_skips_are_visible(self):
        log = self.root / "test.log"
        log.write_bytes(b"Ran 10 tests in 0.20s\r\n\r\nOK (skipped=3)\r\n")
        self.assertEqual(engine.test_counts(log), {"tests": 10, "skipped": 3})
        log.write_bytes(log.read_bytes() + b"Ran 2 tests in 0.1s\n\nOK\n")
        self.assertEqual(engine.test_counts(log), {"tests": 12, "skipped": 3})
        for row in ({}, {"tests": 0, "skipped": 0}, engine.test_counts(log)):
            with self.assertRaisesRegex(ValueError, "missing or skipped"):
                coverage.validate_row("harness", "linux", row)

    def test_metrics_belong_to_one_run_and_every_suite(self):
        report = {"run": "current", "checksPassed": True, "gradleExit": 0, "tier": "medium",
                  "suites": {name: {"ok": True, "passed": 1, "failed": 0, "skipped": 0,
                                    "metrics": [{"name": key, "run": "current"} for key in required]}
                             for name, required in coverage.STRESS.items()}}
        captures = self.root / "software"
        captures.mkdir()
        output = self.root / "stability"
        output.mkdir()
        frames = report["suites"]["gpuEngineTest"]["metrics"]
        frames.clear()
        for name in ("frame.rdc", "extended.rdc"):
            (captures / name).write_bytes(name.encode())
            frames.append({"run": "current", "name": "engineFrame", "digest": hashlib.sha256(name.encode()).hexdigest()})

        def verify():
            (output / "report.json").write_text(json.dumps(report))
            row = inspect(SUITES["stability"], output, name="stability")
            coverage.validate_row("stability", "linux", row)

        verify()
        with patch.dict(frames[0], digest="wrong"), self.assertRaisesRegex(ValueError, "fresh captures"):
            verify()
        with patch.dict(report, run="different"), self.assertRaisesRegex(ValueError, "stale"):
            verify()
        del report["suites"]["gpuFaultTest"]
        with self.assertRaisesRegex(ValueError, "incomplete"):
            verify()

    def test_required_junit_reports_cannot_be_empty_skipped_or_ambiguous(self):
        suite = Suite((), junit=("test/TEST-*.xml",))
        reports = self.root / "build/test-results/test"
        reports.mkdir(parents=True)
        path = reports / "TEST-one.xml"
        for content in ("", "<testcase/>", "<testsuite/>", "<testsuite><testcase><skipped/></testcase></testsuite>"):
            path.write_text(content, encoding="utf-8")
            with self.assertRaises(ValueError):
                inspect(suite, self.root, self.root)
        path.write_text("<testsuite><testcase/></testsuite>", encoding="utf-8")
        self.assertEqual(inspect(suite, self.root, self.root)["tests"], 1)
        (reports / "TEST-two.xml").write_bytes(path.read_bytes())
        with self.assertRaises(ValueError):
            inspect(suite, self.root, self.root)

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

    def test_concurrent_run_cannot_replace_results(self):
        with engine.checkout_lock(self.root):
            with self.assertRaisesRegex(ValueError, "another verification"):
                engine.run(["a"], {}, self.root, {"a": self.ok})
            self.assertFalse((self.root / "results.json").exists())
        self.assertEqual(engine.run(["a"], {}, self.root, {"a": self.ok})["status"], "passed")
