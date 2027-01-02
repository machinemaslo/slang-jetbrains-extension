"""Native verification entry points. Only collect and sdk execute trusted shaders."""

import os
from pathlib import Path
import subprocess
import sys

from dev.targets import kotlin_replay, matrix, run
from .catalog import SPIRV_TOOLS
from .model import ROOT, TRIPLETS, WRAPPER
from .nvidia import compile_fixture


def python(*args):
    subprocess.run([sys.executable, "-B", *args], cwd=ROOT, check=True)


def sdk(output):
    bindir = subprocess.check_output(["llvm-config", "--bindir"], text=True).strip()
    print("Guarded CUDA layout and assembly passed:", compile_fixture(output)["ptx"], flush=True)
    python("-m", "dev.targets.upstream", os.getenv("SLANG_UPSTREAM", ".ci/slang"),
           "--filecheck", Path(bindir) / "FileCheck")
    python("-m", "dev.targets.sdk_probe", "--count", "12", "--callable")
    python("-m", "unittest", "dev.targets.test_sdk_worker", "dev.targets.test_sdk_recovery")


def collect(output, extended):
    for tool in SPIRV_TOOLS:
        subprocess.run([tool, "--version"], check=True)
    if sys.platform == "darwin":
        os.environ["SLANG_METAL_RUN"] = "1"
    manifest = run.collect(Path(os.environ["SLANGC"]), output, extended=extended)
    run.check_required(manifest, extended=extended)
    python("-I", "dev/targets/replay.py", output)


def replay(output):
    bundles = Path(os.environ["SLANG_TARGET_BUNDLES"]).resolve()
    revision = os.getenv("GITHUB_SHA") or subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    for platform, triplet in TRIPLETS.items():
        manifest = run.verify(bundles / f"target-validation-{triplet}-{revision}")
        common = manifest["probes"]["common"]
        if manifest["platform"] != platform or common.get("githubSha") != revision or common["recipeVersion"] != 3:
            raise ValueError(f"unexpected native producer for {triplet}")
        run.check_required(manifest, extended=platform == "linux")
    table = matrix.matrix(bundles)
    fixtures = output / "fixtures"
    kotlin_replay.prepare(bundles, fixtures)
    (output / "matrix.md").write_text(table + "\n", encoding="utf-8")
    if os.getenv("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
            print(table, file=stream)
    for target in ("linux/spirv", "win32/spirv", "darwin/spirv", "win32/dxil", "win32/dxbc"):
        if not (fixtures / target).is_dir():
            raise ValueError(f"missing stages for {target}")
    for target in ("linux/ptx", "linux/llvm-shader-ir", "linux/wgsl", "darwin/metallib"):
        platform, name = target.split("/")
        if not (fixtures / platform / "details" / f"{name}.bin").stat().st_size:
            raise ValueError(f"empty {target}")
    subprocess.run([ROOT / WRAPPER, "fastTest", "--tests", "*RecordedTargetTest", "--rerun"],
                   env=dict(os.environ, SLANG_TARGET_REPLAY=str(fixtures)), check=True)


if __name__ == "__main__":
    mode, directory = sys.argv[1:]
    path = Path(directory).absolute()
    if mode == "sdk":
        sdk(path)
    elif mode == "replay":
        replay(path)
    elif mode in ("collect", "extended"):
        collect(path, mode == "extended")
    else:
        raise ValueError("unknown fixture mode")
