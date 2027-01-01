"""Run local GPU validation and save fresh machine-readable evidence. Never publishes."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import time
import uuid
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
BUILD = ROOT / "build"
TEST_SUITES = {
    "gpuScaleTest": {"mixedDraws", "sharedInclude", "mergedNavigation"},
    "gpuStressTest": {"requestStreams", "rotation"},
    "gpuFaultTest": set(),
    "gpuIdePerformanceTest": {"ide", "cachedLookup", "gutter", "codeVision", "bindingPreparation",
                              "navigation", "typingOverhead"},
    "gpuEngineTest": {"engineFrame"},
}
SUITES = {**TEST_SUITES, "gpuSoakTest": {"soak", "footprint"}}

def collect(suite, run, started):
    cases = []
    metrics = []
    for path in sorted((BUILD / "test-results" / suite).glob("TEST-*.xml")):
        if path.stat().st_mtime_ns < started:
            continue
        root = ET.parse(path).getroot()
        for case in root.findall("testcase"):
            status = next((tag for tag in ("failure", "error", "skipped") if case.find(tag) is not None), "passed")
            cases.append({"test": case.get("classname") + "." + case.get("name"), "status": status,
                          "seconds": float(case.get("time"))})
        for stream in root.iter("system-out"):
            for line in (stream.text or "").splitlines():
                if line.strip().startswith("GPU_METRIC "):
                    metric = json.loads(line.strip().removeprefix("GPU_METRIC "))
                    if metric.get("run") == run:
                        metrics.append(metric)
    missing = SUITES[suite] - {item["name"] for item in metrics}
    passed = sum(case["status"] == "passed" for case in cases)
    failed = sum(case["status"] in {"failure", "error"} for case in cases)
    return {"passed": passed, "failed": failed, "skipped": len(cases) - passed - failed,
            "cases": cases, "metrics": metrics, "missing": sorted(missing),
            "ok": bool(passed and passed == len(cases) and not missing)}

def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def evidence_gaps(results, tier, engines):
    gaps = []
    for suite in SUITES:
        if suite not in results or not results[suite]["ok"]:
            gaps.append(suite)
        elif results[suite]["skipped"]:
            gaps.append(f"{suite}: skipped cases")
    if tier != "extreme":
        gaps.append("extreme tier")
    metrics = [item for suite in results.values() for item in suite["metrics"]]
    replayed = {item["digest"] for item in metrics if item["name"] == "engineFrame"}
    playground = {digest(path) for path in (BUILD / "renderdoc").glob("*.rdc")
                  if path.name in {"frame.rdc", "extended.rdc"}}
    if not (engines - playground) or not engines.issubset(replayed):
        gaps.append("external engine replay")
    soak = next((item for item in metrics if item["name"] == "soak"), {})
    for key, limit in {"elapsedMs": 8 * 3600_000, "projects": 100, "editRestoreCycles": 10_000,
                       "usageLookups": 20_000, "replacements": 5_000, "growthChecked": True}.items():
        if soak.get(key, 0) < limit:
            gaps.append(f"soak: {key} < {limit}")
    return gaps

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tier", choices=("small", "medium", "large", "extreme"), default="small")
    parser.add_argument("--seconds", type=int, default=30, help="Soak duration (1 to 86400 seconds)")
    parser.add_argument("--engine", type=Path, action="append", default=[], help="Trusted external .rdc; repeatable")
    parser.add_argument("--suite", choices=SUITES, action="append", help="Select one suite; repeatable")
    parser.add_argument("--jfr", action="store_true")
    parser.add_argument("--offline", action="store_true")
    parser.add_argument("--require-evidence", action="store_true", help="Fail if local endurance or engine evidence is missing")
    parser.add_argument("--output", type=Path, help="Fresh evidence directory selected by the verification runner")
    args = parser.parse_args()
    if not 1 <= args.seconds <= 86400:
        parser.error("--seconds must be in 1..86400")
    suites = list(dict.fromkeys(args.suite or (SUITES if args.require_evidence else TEST_SUITES)))
    frames = [path.resolve(strict=True) for path in args.engine]
    external = {digest(path) for path in frames}
    env = os.environ.copy()
    run = uuid.uuid4().hex
    env.update(SLANG_GPU_VALIDATION_RUN=run, SLANG_GPU_TIER=args.tier, SLANG_GPU_SOAK_SECONDS=str(args.seconds))
    if "gpuEngineTest" in suites:
        if not frames:
            frames = [Path(env.get("SLANG_RENDERDOC_CAPTURE", BUILD / "renderdoc/frame.rdc")),
                      Path(env.get("SLANG_RENDERDOC_EXTENDED", BUILD / "renderdoc/extended.rdc"))]
        env["SLANG_GPU_ENGINE_CAPTURES"] = os.pathsep.join(map(str, frames))
    command = [str(ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")),
               "--no-daemon", "--max-workers=1", "--continue", *suites]
    if args.offline:
        command.append("--offline")
    if args.jfr:
        command.append("-PgpuJfr=true")
    if args.tier == "extreme":
        command.append("-PgpuValidationHeap=5g")
    directory = args.output or BUILD / "gpu-validation" / run
    directory.mkdir(parents=True, exist_ok=False)
    report = directory / "report.json"
    print(f"Validation report: {report}", flush=True)
    started = time.time_ns()
    status = subprocess.run(command, cwd=ROOT, env=env, check=False).returncode
    results = {suite: collect(suite, run, started) for suite in suites}
    if args.jfr:
        for suite, result in results.items():
            recording = BUILD / "gpu-validation" / f"{suite}.jfr"
            if recording.exists() and recording.stat().st_mtime_ns >= started:
                result["recording"] = recording.replace(directory / recording.name).name
            else:
                result["ok"] = False
                result["missing"].append("JFR recording")
    gaps = evidence_gaps(results, args.tier, external) if args.require_evidence else []
    ok = status == 0 and all(result["ok"] for result in results.values())
    data = {"run": run, "tier": args.tier, "requestedSeconds": args.seconds if "gpuSoakTest" in suites else 0,
            "host": platform.platform(),
            "cpu": platform.processor(), "processors": os.cpu_count(), "startedNs": started,
            "elapsedSeconds": (time.time_ns() - started) / 1e9, "externalDigests": sorted(external),
            "gradleExit": status, "checksPassed": ok and not gaps, "localEvidenceGaps": gaps, "suites": results}
    report.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    for suite, result in results.items():
        print(suite, {k: result[k] for k in ("passed", "failed", "skipped", "missing")})
    if gaps:
        print("Local evidence gaps:", gaps)
    print(report)
    return 0 if ok and not gaps else 1

if __name__ == "__main__":
    raise SystemExit(main())
