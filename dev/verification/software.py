"""Fresh Vulkan frames on a single, explicitly selected Mesa CPU device."""

import json
import os
from pathlib import Path
import re
import subprocess
import sys

from dev.renderdoc.release import results, validate
from .model import ROOT, WRAPPER


def replay_environment(output):
    icd = os.environ["SLANG_LVP_ICD"]
    return dict(os.environ, VK_DRIVER_FILES=icd, VK_ICD_FILENAMES=icd,
                SLANG_RENDERDOC_CAPTURE=str(output / "frame.rdc"),
                SLANG_RENDERDOC_EXTENDED=str(output / "extended.rdc"),
                SLANG_RENDERDOC_FIXTURE=str(ROOT / "dev/playground/renderdoc"))


def capture(output):
    env = replay_environment(output)
    info = subprocess.check_output(["vulkaninfo", "--summary"], text=True, env=env, timeout=30)
    devices = re.findall(r"deviceName\s*=\s*(.+)", info)
    if len(devices) != 1 or not devices[0].startswith("llvmpipe") or "PHYSICAL_DEVICE_TYPE_CPU" not in info:
        raise ValueError("expected only Mesa llvmpipe")
    output.mkdir(parents=True, exist_ok=False)
    env["SLANG_CAPTURE_OUTPUT"] = str(output)
    proc = subprocess.run([sys.executable, "-B", "dev/renderdoc/run.py", "--validate", "--extended"], cwd=ROOT,
                          stdout=subprocess.PIPE, text=True, env=env, timeout=600)
    log = proc.stdout
    print(log)
    proc.check_returncode()
    if log.splitlines().count("Captured resolve and tonemap on " + devices[0]) != 2:
        raise ValueError("capture device mismatch")
    report = {"device": devices[0], "kind": "software", "fixtures": ["basic", "extended"], "trace": "passed"}
    (output / "software.json").write_text(json.dumps(report, indent=2), encoding="utf-8")


def replay(output, captures):
    env = replay_environment(captures)
    subprocess.run([ROOT / WRAPPER, "cleanRenderDocTest", "renderDocTest", "--rerun", "--stacktrace"],
                   cwd=ROOT, env=env, check=True)
    sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    report = json.loads((captures / "software.json").read_text(encoding="utf-8"))
    report.update(results(ROOT, sha))
    validate(report, env.get("GITHUB_SHA", sha))
    output.mkdir(parents=True, exist_ok=False)
    (output / "software.json").write_text(json.dumps(report, indent=2), encoding="utf-8")


if __name__ == "__main__":
    directory = Path(sys.argv[1]).absolute()
    if sys.argv[2:3] == ["--ide"]:
        replay(directory, Path(sys.argv[3]).absolute())
    else:
        capture(directory)
