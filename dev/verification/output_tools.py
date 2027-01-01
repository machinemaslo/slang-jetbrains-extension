"""Run the strict IDE output checks with the same compilers as native collection."""

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

from .coverage import CASES
from .model import ROOT, WRAPPER


def verify(output):
    output.mkdir(parents=True, exist_ok=False)
    env = dict(os.environ, SLANG_VERIFY_OUTPUT_TOOLS="1")
    if not shutil.which("dxa"):
        sdk = Path(shutil.which("dxc")).resolve().parents[1]
        subprocess.run(["clang++", "-std=c++17", Path(__file__).with_name("dxa.cpp"), "-I", sdk / "include",
                        "-L", sdk / "lib", "-ldxcompiler", f"-Wl,-rpath,{sdk / 'lib'}", "-o", output / "dxa"],
                       check=True)
        env["PATH"] = str(output) + os.pathsep + env["PATH"]
    cases = CASES["output-tools"]
    selectors = [arg for case in cases for arg in ("--tests", "*" + case)]
    subprocess.run([ROOT / WRAPPER, ":test", *selectors, "--rerun", "--console=plain"],
                   cwd=ROOT, env=env, check=True)
    (output / "strict.json").write_text(json.dumps({"cases": cases, "assembler": shutil.which("dxa", path=env["PATH"])}),
                                        encoding="utf-8")


if __name__ == "__main__":
    verify(Path(sys.argv[1]).absolute())
