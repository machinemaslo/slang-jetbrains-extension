"""Record a local Vulkan replay for protected main, or validate that report in Actions."""

import json
import os
from pathlib import Path
import subprocess
import sys
import time
import xml.etree.ElementTree as ET


required = {"readsStandalonePlaygroundCapture(Path)", "editingOnlyTheExtendedFramePreservesTheBasicCapture(Path)"}


def validate(report, sha):
    if (not isinstance(report, dict) or report.get("sha") != sha or type(report.get("time")) is not int
            or not 0 <= time.time() - report["time"] <= 7 * 86400):
        raise ValueError("Replay must be for this commit and at most seven days old")
    passed = report.get("passed")
    skipped = report.get("skipped", [])
    if (not isinstance(passed, list) or not isinstance(skipped, list)
            or not all(isinstance(name, str) for name in passed + skipped)
            or not required.issubset(passed) or required.intersection(skipped) or report.get("failed") != []):
        raise ValueError("Missing, skipped or failing replay tests")


def revision():
    def output(*args):
        return subprocess.check_output(args, text=True).strip()

    sha = output("git", "rev-parse", "HEAD")
    if output("git", "status", "--porcelain") or sha != output("gh", "api", "repos/{owner}/{repo}/commits/main", "--jq", ".sha"):
        raise SystemExit("Use a clean checkout of the current GitHub main commit")
    return sha


def record():
    sha = revision()
    root = Path.cwd()
    subprocess.run([sys.executable, "dev/renderdoc/run.py", "--validate", "--extended"], check=True)
    env = dict(os.environ, SLANG_RENDERDOC_CAPTURE=str(root / "build/renderdoc/frame.rdc"),
               SLANG_RENDERDOC_EXTENDED=str(root / "build/renderdoc/extended.rdc"),
               SLANG_RENDERDOC_FIXTURE=str(root / "dev/playground/renderdoc"))
    subprocess.run(["./gradlew", "cleanRenderDocTest", "renderDocTest", "--rerun"], env=env, check=True)
    report = results(root, sha)
    validate(report, revision())
    subprocess.run(["gh", "variable", "set", "REPLAY_REPORT", "--env", "trusted-replay"],
                   input=json.dumps(report), text=True, check=True)


def results(root, sha):
    report = {"sha": sha, "time": int(time.time()), "passed": [], "skipped": [], "failed": []}
    for path in sorted((root / "build/test-results/renderDocTest").glob("TEST-*.xml")):
        for case in ET.parse(path).iter("testcase"):
            if case.find("failure") is not None or case.find("error") is not None:
                key = "failed"
            elif case.find("skipped") is not None:
                key = "skipped"
            else:
                key = "passed"
            report[key].append(case.attrib["name"])
    return report


if __name__ == "__main__":
    if sys.argv[1:] == ["--check"]:
        if not os.environ.get("REPLAY_REPORT"):
            raise SystemExit("Run python3 dev/renderdoc/release.py on the trusted GPU machine first")
        evidence = json.loads(os.environ["REPLAY_REPORT"])
        validate(evidence, os.environ["GITHUB_SHA"])
        Path("replay-report.json").write_text(json.dumps(evidence, indent=2) + "\n")
    elif not sys.argv[1:]:
        record()
    else:
        raise SystemExit("Usage: release.py [--check]")
