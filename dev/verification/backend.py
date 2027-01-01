"""Focused developer checks using the same recipes as the native matrix.

These diagnostics cannot substitute for a complete replayable native bundle.
"""

import argparse
import os
from pathlib import Path
import shutil
import sys

from dev.targets import evidence, run


TARGETS = {
    "cpu": ("cpp", "llvm-shader-ir"),
    "cuda": ("cuda", "cuh", "ptx"),
    "webgpu": (),  # The portable sequence has its own worker.
    "spirv": ("spirv", "spirv-asm"),
    "hlsl": ("hlsl",),
}


def collect(name, compiler, output):
    output.mkdir(parents=True, exist_ok=False)
    common = output / "common"
    common.mkdir()
    shutil.copyfile(evidence.SOURCE, common / evidence.SOURCE.name)
    report = {"backend": name, "source": evidence.sha256(evidence.SOURCE),
              "compiler": evidence.sha256(compiler), "tools": {}, "targets": {}}
    required = {}
    for target in TARGETS[name]:
        artifact = run.compile_target(common, compiler, target, False)
        record = report["targets"][target] = {"artifact": artifact}
        required[target] = artifact
        if name in ("spirv", "hlsl"):
            validation = run.validate(common, report["tools"], target, artifact, report["targets"])
            record["validation"] = required[target + ".validation"] = validation
    if name in ("cpu", "webgpu", "cuda"):
        if name == "cuda":
            # This dedicated subprocess checks the compiler only. A device
            # run has its own suite and may require a separate provider.
            os.environ.pop("SLANG_CUDA_RUN", None)
        probe = run.collect_probe("wgsl" if name == "webgpu" else name, compiler, output)
        report["probe"] = probe
        required["validation"] = probe["validation"]
        if name == "cuda":
            from .nvidia import payload

            _, report["guarded"] = payload(output / "guarded")
            for key in ("ptx", "nvrtc"):
                required[key] = probe["checks"][key]
        else:
            required["runtime"] = probe["runtime"]
    evidence.save(output / "report.json", report)
    for key, check in required.items():
        print(key, check["status"], check.get("reason", ""))
    statuses = {r["status"] for r in required.values()}
    if statuses == {"passed"}:
        return 0
    return 77 if statuses <= {"passed", "unavailable", "missing"} else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("name", choices=TARGETS)
    parser.add_argument("compiler", type=Path)
    parser.add_argument("output", type=Path)
    options = parser.parse_args()
    sys.exit(collect(options.name, options.compiler.absolute(), options.output))
