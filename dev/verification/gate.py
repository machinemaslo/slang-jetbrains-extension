"""Evaluate data-only check reports against the current Actions run."""

import json
import os
from pathlib import Path

from dev.targets.replay import parse_json
from .catalog import SUITES, plan
from . import coverage
from .policy import required
from .report import candidate


def validate(report, check, identity):
    if (not isinstance(report, dict) or type(report.get("schema")) is not int
            or report["schema"] != 1 or report.get("provider") != "github"):
        raise ValueError("invalid report")
    env = report.get("environment")
    if not isinstance(env, dict) or any(env.get(key) != value for key, value in identity.items()):
        raise ValueError("wrong repository, run or revision")
    if report.get("platform") != check.platform or env.get("os") != check.platform:
        raise ValueError("wrong platform")
    expected = plan(check.suites)
    rows = report.get("results")
    if report.get("plan") != expected or not isinstance(rows, dict) or set(rows) != set(expected):
        raise ValueError("incomplete or unexpected suite inventory")
    for suite in expected:
        row = rows[suite]
        if not isinstance(row, dict) or row.get("status") != "passed":
            raise ValueError(f"{suite} did not pass")
        if SUITES[suite].junit and "tests" not in row:
            raise ValueError(f"{suite} missing JUnit counts")
        coverage.validate_row(suite, check.platform, row)
        if suite in coverage.CAPTURE_SUITES and row["captures"] != rows["software"]["captures"]:
            raise ValueError(f"{suite}: mismatched capture evidence")
    if report.get("status") != "passed" or "firstProblem" in report:
        raise ValueError("unsuccessful report")


def evaluate(event, jobs, artifacts, directory, identity):
    coverage.check_registry()
    rows = {}
    plugins = {}
    for key, check in required(event).items():
        problems = []
        status = jobs.get(check.job, {}).get("result")
        if status != "success":
            problems.append(f"{check.job}: {status or 'missing'}")
        names = check.artifacts
        if check.suites:
            prefix = "check-" + key
            names += (prefix,)
            path = directory / f"{prefix}-{identity['revision']}" / "results.json"
            try:
                if path.is_symlink() or path.stat().st_size > 1 << 20:
                    raise ValueError("invalid report file")
                report = parse_json(path.read_bytes())
                validate(report, check, identity)
                if "plugin" in check.suites:
                    plugins[key] = report["results"]["plugin"]
            except (OSError, ValueError, RecursionError) as error:
                problems.append(str(error) if type(error) is ValueError else "missing or malformed report")
        for name in names:
            if artifacts.count(f"{name}-{identity['revision']}") != 1:
                problems.append(f"missing or duplicate {name}")
        rows[key] = {"platform": check.platform, "suites": plan(check.suites), "problems": problems}
    if len(plugins) == 3:
        executed = {case for result in plugins.values() for case in result["executed"]}
        # These cases run under separate Gradle selectors with their own gates.
        separate = set(coverage.CASES["output-tools"] + coverage.CASES["backend.replay"] + coverage.CASES["mcp"])
        separate.add("MsBuildReflectionTest.buildsTheProjectConfigurationsSelectedByTheSolution")
        for key, result in plugins.items():
            missing = sorted(set(result["excluded"]) - executed - separate)
            if missing:
                rows[key]["problems"].append("never executed: " + ", ".join(missing))
    return rows


def gate(directory, inventory):
    identity = {"revision": os.environ["GITHUB_SHA"], "run": os.environ["GITHUB_RUN_ID"],
                "repository": os.environ["GITHUB_REPOSITORY"]}
    rows = evaluate(os.environ["GITHUB_EVENT_NAME"], json.loads(os.environ["JOB_RESULTS"]),
                    inventory.read_text(encoding="utf-8").splitlines(), directory, identity)
    passed = all(not row["problems"] for row in rows.values())
    verdict = "passed" if passed else "blocked"
    text = candidate(verdict, identity["revision"], rows)
    print(text)
    root = Path("build/candidate")
    root.mkdir(parents=True, exist_ok=True)
    (root / "summary.md").write_text(text, encoding="utf-8")
    (root / "results.json").write_text(json.dumps({**identity, "status": verdict, "checks": rows}, indent=2) + "\n",
                                       encoding="utf-8")
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
            stream.write(text)
    return int(not passed)
