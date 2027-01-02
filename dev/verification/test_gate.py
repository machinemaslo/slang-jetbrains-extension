"""Exercise the same coverage evaluator used by candidate, without GitHub access."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

from . import coverage
from .catalog import plan
from .gate import evaluate
from .model import ROOT, TRIPLETS
from .policy import BUILD, PRE_MERGE, required
from .test_safety import fixture_report


class CandidateTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)
        self.identity = {"run": "42", "repository": "example/plugin", "revision": "abc"}
        self.jobs = {}
        self.artifacts = []
        for name, check in PRE_MERGE.items():
            self.jobs[check.job] = {"result": "success"}
            self.artifacts.extend(f"{item}-abc" for item in check.artifacts)
            if not check.suites:
                continue
            folder = self.directory / f"check-{name}-abc"
            folder.mkdir()
            self.artifacts.append(folder.name)
            suites = plan(check.suites)
            data = {"schema": 1, "platform": check.platform, "provider": "github", "status": "passed",
                    "environment": {**self.identity, "os": check.platform}, "plan": suites,
                    "results": {suite: {"status": "passed", "tests": 20, "skipped": 0,
                                       "cases": coverage.required_cases(suite, check.platform)} for suite in suites}}
            for suite in ("native", "extended", "backend.replay"):
                if suite in suites:
                    platforms = TRIPLETS if suite == "backend.replay" else (check.platform,)
                    data["results"][suite]["targets"] = {key: coverage.contracts(key) for key in platforms}
            if "frontend" in suites:
                data["results"]["frontend"]["frontend"] = {
                    target: {"positiveNs": [1, 2, 3], "negative": "E30015"} for target in coverage.TARGETS
                }
            if "safety" in suites:
                data["results"]["safety"]["safety"] = fixture_report()
            if "validation-benchmark" in suites:
                data["results"]["validation-benchmark"]["timings"] = dict.fromkeys(coverage.REQUIRED_METRICS, [3, 1, 2, 3, 3])
            if "plugin" in suites:
                plugin = data["results"]["plugin"]
                plugin.update(executed=plugin["cases"].copy(), excluded=[], tests=len(plugin["cases"]))
            if "stability" in suites:
                metrics = {key: sorted(values) for key, values in coverage.STRESS.items()}
                data["results"]["stability"].update(tier="medium", metrics=metrics)
                for suite in ("software", "software-ide", "benchmark", "stability"):
                    data["results"][suite]["captures"] = ["a" * 64, "b" * 64]
            (folder / "results.json").write_text(json.dumps(data), encoding="utf-8")

    def problems(self, event="pull_request", jobs=None, artifacts=None):
        rows = evaluate(event, self.jobs if jobs is None else jobs,
                        self.artifacts if artifacts is None else artifacts, self.directory, self.identity)
        return {name for name, row in rows.items() if row["problems"]}

    def test_event_policy_and_failed_jobs(self):
        for event in ("pull_request", "merge_group", "push", "workflow_dispatch", "schedule"):
            self.assertIs(required(event), PRE_MERGE if event in ("pull_request", "merge_group") else BUILD)
            jobs = {c.job: self.jobs[c.job] for c in required(event).values()}
            self.assertFalse(self.problems(event, jobs))
            for name in jobs:
                self.assertTrue(self.problems(event, {k: v for k, v in jobs.items() if k != name}))
                for status in ("cancelled", "skipped", "failure"):
                    self.assertTrue(self.problems(event, {**jobs, name: {"result": status}}))
        with self.assertRaises(ValueError):
            required("pull_request_target")

    def test_every_package_and_report_is_required_once(self):
        for name in self.artifacts:
            with self.subTest(name=name):
                stale = [item if item != name else name + "-old" for item in self.artifacts]
                self.assertTrue(self.problems(artifacts=stale))
                self.assertTrue(self.problems(artifacts=[*self.artifacts, name]))

    def test_platform_exclusion_requires_a_passing_owner(self):
        path = self.directory / "check-plugin-ubuntu-latest-abc/results.json"
        data = json.loads(path.read_bytes())
        excluded = data["results"]["plugin"]["excluded"]
        excluded.extend(coverage.PLATFORM_CASES["win32"])
        path.write_text(json.dumps(data))
        self.assertFalse(self.problems())
        excluded.append("AnotherTest.neverRun")
        path.write_text(json.dumps(data))
        self.assertEqual(self.problems(), {"plugin-ubuntu-latest"})

    def test_frontend_requires_every_control_and_enforces_median_budget(self):
        path = self.directory / "check-fixtures-x64-linux-abc/results.json"
        data = json.loads(path.read_bytes())
        rows = data["results"]["frontend"]["frontend"]
        for change in ({"negative": "E52009"}, {"positiveNs": []}, {"positiveNs": [True, 1, 2]},
                       {"positiveNs": [1, 1_500_000_001, 2_000_000_000]}):
            rows["cuobj"] = {**rows["cuda"], **change}
            path.write_text(json.dumps(data))
            self.assertEqual(self.problems(), {"fixtures-x64-linux"})
        del rows["cuobj"]
        path.write_text(json.dumps(data))
        self.assertEqual(self.problems(), {"fixtures-x64-linux"})

    def test_missing_performance_metric_blocks_candidate(self):
        path = self.directory / "check-software-abc/results.json"
        data = json.loads(path.read_bytes())
        data["results"]["software-ide"]["captures"].reverse()
        path.write_text(json.dumps(data))
        self.assertEqual(self.problems(), {"software"})
        data["results"]["software-ide"]["captures"].reverse()
        data["results"]["stability"]["metrics"]["gpuIdePerformanceTest"].remove("typingOverhead")
        path.write_text(json.dumps(data))
        self.assertEqual(self.problems(), {"software"})

    def test_lost_target_case_or_validator_blocks_candidate(self):
        for key, suite in (("fixtures-x64-linux", "extended"), ("fixtures-x64-osx", "native"),
                           ("fixtures-x64-windows", "native"), ("replay", "backend.replay")):
            path = self.directory / f"check-{key}-abc/results.json"
            original = path.read_bytes()
            data = json.loads(original)
            targets = data["results"][suite]["targets"]
            for platform, checks in targets.items():
                name = next(t for t, row in coverage.OUTPUTS.items() if row[0] == platform)
                checks[name].pop()
                path.write_text(json.dumps(data))
                self.assertEqual(self.problems(), {key})
                checks[name] = coverage.contracts(platform)[name]
            path.write_bytes(original)
        path = self.directory / "check-plugin-ubuntu-latest-abc/results.json"
        data = json.loads(path.read_bytes())
        data["results"]["plugin"]["cases"].pop()
        path.write_text(json.dumps(data))
        self.assertEqual(self.problems(), {"plugin-ubuntu-latest"})

    def test_cli_writes_current_decision_even_after_a_previous_pass(self):
        inventory = self.directory / "artifacts"
        env = dict(os.environ, PYTHONPATH=str(ROOT), GITHUB_EVENT_NAME="pull_request",
                   GITHUB_SHA="abc", GITHUB_RUN_ID="42", GITHUB_REPOSITORY="example/plugin",
                   GITHUB_STEP_SUMMARY=str(self.directory / "summary"), JOB_RESULTS=json.dumps(self.jobs))
        report = self.directory / "build/candidate"
        for artifacts, code, verdict in ((self.artifacts, 0, "passed"), ([], 1, "blocked")):
            inventory.write_text("\n".join(artifacts), encoding="utf-8")
            result = subprocess.run([sys.executable, "-B", "-m", "dev.verification", "gate", self.directory, inventory],
                                    env=env, cwd=self.directory, capture_output=True, text=True)
            self.assertEqual(result.returncode, code, result.stderr)
            self.assertEqual(json.loads((report / "results.json").read_bytes())["status"], verdict)
            self.assertIn(f"Candidate: {verdict}", (report / "summary.md").read_text(encoding="utf-8"))

    def test_report_substitution_and_contradictions(self):
        path = self.directory / "check-replay-abc/results.json"
        data = json.loads(path.read_bytes())
        env = data["environment"]
        changes = [{"environment": {**env, field: "other"}} for field in env]
        changes.extend([{"platform": "other"}, {"provider": "local"}, {"status": "failed"},
                        {"plan": []}, {"results": {}}, {"firstProblem": "backend.replay"}])
        for row in ({"status": "blocked"}, {"status": "passed"}, {"status": "passed", "tests": 2, "skipped": 1}):
            changes.append({"results": {"backend.replay": row}})
        for change in changes:
            path.write_text(json.dumps({**data, **change}), encoding="utf-8")
            self.assertEqual(self.problems(), {"replay"}, change)
        for invalid in (b"", b"[]", b'{"schema":1,"schema":1}', b"!" * 1_048_577):
            path.write_bytes(invalid)
            self.assertEqual(self.problems(), {"replay"})
        path.unlink()
        self.assertEqual(self.problems(), {"replay"})
