"""Regression checks for the local evidence gate. Run with python3 -m unittest dev.test_gpu_validation."""

import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from dev import gpu_validation as validation

class ValidationReportTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.build = Path(directory.name)
        override = patch.object(validation, "BUILD", self.build)
        override.start()
        self.addCleanup(override.stop)

    def test_stale_metrics_and_failed_cases_cannot_pass(self):
        suite = "gpuEngineTest"
        path = self.build / "test-results" / suite / "TEST-engine.xml"
        path.parent.mkdir(parents=True)
        xml = """<testsuite>
            <testcase classname="Engine" name="replay" time="1.2"></testcase>
            <system-out>GPU_METRIC {"name":"engineFrame","run":"current"}</system-out>
        </testsuite>"""
        path.write_text(xml, encoding="utf-8")
        self.assertTrue(validation.collect(suite, "current", 0)["ok"])
        self.assertFalse(validation.collect(suite, "other", 0)["ok"])
        self.assertFalse(validation.collect(suite, "current", path.stat().st_mtime_ns + 1)["ok"])
        path.write_text(xml.replace("</testcase>", "<failure/></testcase>"), encoding="utf-8")
        self.assertFalse(validation.collect(suite, "current", 0)["ok"])
        skipped = '<testcase classname="Engine" name="second" time="0"><skipped/></testcase>'
        path.write_text(xml.replace("</testsuite>", skipped + "</testsuite>"), encoding="utf-8")
        self.assertFalse(validation.collect(suite, "current", 0)["ok"])

    def test_gate_requires_external_digest_and_completed_endurance_work(self):
        fixture = self.build / "renderdoc" / "frame.rdc"
        fixture.parent.mkdir()
        fixture.write_bytes(b"fixture")
        local = validation.digest(fixture)
        results = {suite: {"ok": True, "skipped": 0, "metrics": []} for suite in validation.SUITES}
        frames = results["gpuEngineTest"]["metrics"]
        frames.append({"name": "engineFrame", "digest": local})
        self.assertIn("external engine replay", validation.evidence_gaps(results, "extreme", {local}))
        self.assertIn("external engine replay", validation.evidence_gaps(results, "extreme", {"external"}))
        frames.append({"name": "engineFrame", "digest": "external"})
        self.assertTrue(validation.evidence_gaps(results, "extreme", {"external"}))
        results["gpuSoakTest"]["metrics"].append({
            "name": "soak", "elapsedMs": 28_800_000, "projects": 100, "editRestoreCycles": 10_000,
            "usageLookups": 20_000, "replacements": 5_000, "growthChecked": True,
        })
        self.assertEqual([], validation.evidence_gaps(results, "extreme", {"external"}))
        results["gpuFaultTest"]["skipped"] = 1
        self.assertTrue(validation.evidence_gaps(results, "extreme", {"external"}))

    def test_default_run_only_selects_bounded_tests(self):
        with (patch("sys.argv", ["gpu_validation.py"]),
              patch.object(validation.subprocess, "run", side_effect=InterruptedError) as run,
              self.assertRaises(InterruptedError)):
            validation.main()
        selected = set(run.call_args.args[0]).intersection(validation.SUITES)
        self.assertEqual(selected, set(validation.SUITES) - {"gpuSoakTest"})
