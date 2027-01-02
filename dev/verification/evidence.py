"""Inspect outputs before a dependent suite can overwrite them."""

import re
import shutil
import sys
import xml.etree.ElementTree as ET

from dev.gpu_validation import digest
from dev.targets.replay import parse_json
from .model import ROOT
from . import coverage


def benchmark_samples(text):
    samples = {}
    for match in re.finditer(r"(?m)^\s*Validation ([\w.]+) n=(\d+) p50=(\d+) p95=(\d+) p99=(\d+) "
                             r"max=(\d+) raw=([\d,]+)\s*$", text):
        name, count, p50, p95, p99, maximum, raw = match.groups()
        values = sorted(map(int, raw.split(",")))
        if name in samples or len(values) != int(count) or len(values) > 1000:
            raise ValueError(f"duplicate or incomplete benchmark: {name}")
        percentiles = [values[(p * len(values) - 1) // 100] for p in (50, 95, 99, 100)]
        if percentiles != list(map(int, (p50, p95, p99, maximum))):
            raise ValueError(f"invalid benchmark percentiles: {name}")
        samples[name] = [len(values), *percentiles]
    return samples


def test_counts(log):
    """Count every completed unittest invocation in a combined log."""
    with log.open("rb") as stream:
        summaries = re.findall(rb"^Ran (\d+) tests? in [\d.]+s\s+OK(?: \(([^)]*)\))?\s*$", stream.read(), re.M)
    if not summaries:
        return {}
    skipped = sum(int(n) for _, details in summaries for n in re.findall(rb"skipped=(\d+)", details))
    return {"tests": sum(int(n) for n, _ in summaries), "skipped": skipped}


def inspect(suite, output, root=ROOT, *, name=None):
    if "{output}" in suite.command:
        for filename in suite.outputs:
            path = output / filename
            if not path.is_file() or not path.stat().st_size:
                raise ValueError(f"missing or empty {filename}")
    for directory in suite.preserve:
        shutil.copytree(root / directory, output / directory)
    count = 0
    row = {}
    for pattern in suite.junit:
        reports = list((root / "build/test-results").glob(pattern))
        if len(reports) != 1:
            raise ValueError(f"expected one report: {pattern}")
        try:
            report = ET.parse(reports[0])
            cases = report.findall("testcase")
        except ET.ParseError as error:
            raise ValueError(f"malformed test report: {pattern}") from error
        if not cases or any(case.find(tag) is not None for case in cases for tag in ("failure", "error", "skipped")):
            raise ValueError(f"required tests did not all pass: {pattern}")
        count += len(cases)
        if name == "validation-benchmark":
            row["timings"] = benchmark_samples("\n".join(node.text or "" for node in report.iter("system-out")))
    if name == "frontend":
        row["frontend"] = parse_json((output / "report.json").read_bytes())
    if name == "safety":
        row["safety"] = parse_json((output / "report.json").read_bytes())
    if name in coverage.CAPTURE_SUITES:
        captures = output if name == "software" else output.parent / "software"
        row["captures"] = [digest(captures / filename) for filename in ("frame.rdc", "extended.rdc")]
    if name == "stability":
        report = parse_json((output / "report.json").read_bytes())
        try:
            if report["checksPassed"] is not True or report["gradleExit"] != 0:
                raise ValueError("failed stability checks")
            frames = report["suites"]["gpuEngineTest"]["metrics"]
            if sorted(m["digest"] for m in frames if m["name"] == "engineFrame") != sorted(row["captures"]):
                raise ValueError("engine replay does not match fresh captures")
            row.update(tier=report["tier"], metrics={})
            for suite_name, result in report["suites"].items():
                if (result["ok"] is not True or result["skipped"] or result["failed"] or not result["passed"]
                        or any(m["run"] != report["run"] for m in result["metrics"])):
                    raise ValueError(f"incomplete or stale results: {suite_name}")
                count += result["passed"]
                row["metrics"][suite_name] = sorted({m["name"] for m in result["metrics"]})
        except (AttributeError, KeyError, TypeError) as error:
            raise ValueError("malformed stability report") from error
    expected = coverage.required_cases(name, sys.platform)
    if expected:
        directory = {"backend.replay": "fastTest", "benchmark": "benchmarkGpu", "validation-benchmark": "validationBenchmark",
                     "software-ide": "renderDocTest"}.get(name, "test")
        results = root / "build/test-results" / directory
        passed = set()
        executed, excluded = [], []
        for path in results.glob("TEST-*.xml"):
            try:
                for case in ET.parse(path).findall("testcase"):
                    key = case.get("classname", "").split(".")[-1] + "." + case.get("name", "").split("(")[0]
                    if case.find("failure") is not None or case.find("error") is not None:
                        raise ValueError(f"unsuccessful test: {key}")
                    if case.find("skipped") is not None:
                        if name != "plugin":
                            raise ValueError(f"skipped required test: {key}")
                        excluded.append(key)
                    else:
                        executed.append(key)
                    if key in expected:
                        if key in passed or case.find("skipped") is not None:
                            raise ValueError(f"duplicate or unsuccessful test: {key}")
                        passed.add(key)
            except ET.ParseError as error:
                raise ValueError(f"malformed test report: {path.name}") from error
        if passed != set(expected):
            raise ValueError("missing required tests: " + ", ".join(sorted(set(expected) - passed)))
        row["cases"] = expected
        count = len(executed)
        if name == "plugin":
            row["executed"] = sorted(executed)
            row["excluded"] = sorted(excluded)
    if count:
        row.update(tests=count, skipped=0)
    targets = coverage.collect(name, output)
    if targets:
        row["targets"] = targets
    return row
