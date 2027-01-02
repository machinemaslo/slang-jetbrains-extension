"""Measure pinned Linux slangc source checks, including process startup, without requesting reflection."""

import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

from . import coverage, toolchains


SOURCE = """uint twice(uint x) { return x * 2; }
[shader("compute")]
[numthreads(1, 1, 1)]
void main() { uint y = twice(3); }
"""


def probe(compiler, directory, target, invalid):
    output = "file.cubin" if target == "cuobj" else "file.unused"
    source = "invalid.slang" if invalid else "valid.slang"
    command = [compiler, source, "-entry", "main", "-target", target, "-no-codegen", "-o", output]
    start = time.perf_counter_ns()
    result = subprocess.run(command, cwd=directory, capture_output=True, text=True, timeout=10)
    elapsed = time.perf_counter_ns() - start
    if (directory / output).exists() or result.stdout:
        raise ValueError(f"{command}: unexpected output with -no-codegen")
    if invalid:
        if (result.returncode != 255 or not result.stderr.startswith("error[E30015]:")
                or "invalid.slang:4:" not in result.stderr or "missingFunction" not in result.stderr):
            raise ValueError(f"{command}: expected undefined identifier E30015, got {result.returncode}: {result.stderr}")
    elif result.returncode or result.stderr:
        raise ValueError(f"{command}: expected clean success, got {result.returncode}: {result.stderr}")
    return elapsed


def run(compiler, output):
    if sys.platform != "linux" or toolchains.version(compiler) != toolchains.SLANG["version"]:
        raise ValueError("requires pinned Linux slangc")
    help_text = subprocess.check_output([compiler, "-h", "target"], text=True, timeout=10)
    advertised = re.findall(r"^  ([\w-]+)[:,]", help_text, re.M)
    if sorted(advertised) != coverage.TARGETS:
        raise ValueError(f"unexpected slangc targets: {advertised}")

    rows = {}
    with tempfile.TemporaryDirectory() as temp:
        directory = Path(temp)
        (directory / "valid.slang").write_text(SOURCE, encoding="utf-8")
        (directory / "invalid.slang").write_text(SOURCE.replace("twice(3)", "missingFunction(3)"), encoding="utf-8")
        for target in coverage.TARGETS:
            samples = [probe(compiler, directory, target, False) for _ in range(3)]
            probe(compiler, directory, target, True)
            rows[target] = {"positiveNs": samples, "negative": "E30015"}
            print(target, rows[target], flush=True)

    output.mkdir(parents=True, exist_ok=True)
    (output / "report.json").write_text(json.dumps(rows, indent=2) + "\n", encoding="utf-8")
    coverage.validate_frontend(rows)


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True), Path(sys.argv[2]))
