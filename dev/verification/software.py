"""Fresh Vulkan frames on a single, explicitly selected Mesa CPU device."""

import json
import os
from pathlib import Path
import re
import subprocess
import sys

from dev.renderdoc.release import results, validate
from .registry import ROOT, WRAPPER


def capture(output, ide=False):
    override = os.getenv("SLANG_LVP_ICD")
    choices = [Path(override)] if override else sorted(Path("/usr/share/vulkan/icd.d").glob("lvp*json"))
    if len(choices) != 1 or not choices[0].is_file():
        raise ValueError("expected one Mesa Lavapipe ICD; set SLANG_LVP_ICD")
    icd = str(choices[0].resolve())
    env = dict(os.environ, VK_DRIVER_FILES=icd, VK_ICD_FILENAMES=icd)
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
    if ide:
        env.update(SLANG_RENDERDOC_CAPTURE=str(output / "frame.rdc"),
                   SLANG_RENDERDOC_EXTENDED=str(output / "extended.rdc"),
                   SLANG_RENDERDOC_FIXTURE=str(ROOT / "dev/playground/renderdoc"))
        subprocess.run([ROOT / WRAPPER, "cleanRenderDocTest", "renderDocTest", "--rerun", "--stacktrace"],
                       cwd=ROOT, env=env, check=True)
        sha = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
        report.update(results(ROOT, sha))
        validate(report, env.get("GITHUB_SHA", sha))
    (output / "software.json").write_text(json.dumps(report, indent=2), encoding="utf-8")


if __name__ == "__main__":
    capture(Path(sys.argv[1]).absolute(), "--ide" in sys.argv[2:])
