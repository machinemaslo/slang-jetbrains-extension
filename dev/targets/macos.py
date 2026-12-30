"""Generate MSL and independently check the fill fixture on native macOS."""

import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile


def probe(slangc: Path, output: Path, source: Path) -> dict:
    output.mkdir(parents=True, exist_ok=True)
    directory = Path(tempfile.mkdtemp(prefix="metal-", dir=output)).resolve()
    report = {"platform": platform.platform(), "directory": directory.name, "commands": {}}

    def run(name, *args):
        command = list(map(str, args))
        log = report["commands"][name] = {"argv": command}
        try:
            result = subprocess.run(command, capture_output=True, text=True, errors="replace", timeout=120)
        except (OSError, subprocess.TimeoutExpired) as error:
            log["error"] = str(error)
            return None
        log.update(exit=result.returncode, stdout=result.stdout, stderr=result.stderr)
        return result.returncode

    def stage(name, status, reason=""):
        report[name] = {"status": status, "reason": reason}

    def finish():
        (directory / "check-fill").unlink(missing_ok=True)
        for file in directory.iterdir():
            if file.is_file():
                report.setdefault("sha256", {})[file.name] = hashlib.sha256(file.read_bytes()).hexdigest()
        (output / "macos.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        return report

    msl = directory / "fill.metal"
    air = directory / "fill.air"
    library = directory / "fill.metallib"
    stage("compile", "unavailable", "Requires generated MSL and Apple's Metal toolchain")
    stage("runtime", "unavailable", "Requires a compiled Metal library")
    if not shutil.which(str(slangc)):
        stage("generation", "unavailable", "slangc not executable")
    else:
        run("slang-version", slangc, "-version")
        code = run("generate", slangc, source, "-entry", "main", "-stage", "compute",
                   "-target", "metal", "-o", msl)
        if code == 0 and msl.is_file() and "kernel" in msl.read_text(errors="replace"):
            stage("generation", "passed")
        else:
            stage("generation", "failed", "No successful MSL kernel generation")

    if platform.system() != "Darwin" or not shutil.which("xcrun"):
        stage("tools", "unavailable", "Requires macOS with xcrun")
        return finish()

    xcrun = ("xcrun", "--sdk", "macosx")
    run("xcode-version", "xcodebuild", "-version")
    run("sdk-version", *xcrun, "--show-sdk-version")
    missing = [tool for tool in ("metal", "metallib") if run("find-" + tool, *xcrun, "--find", tool) != 0]
    if missing:
        stage("tools", "unavailable", "Cannot locate " + ", ".join(missing))
        return finish()
    # Xcode can find a stub even when the optional Metal component is absent.
    if run("metal-version", *xcrun, "metal", "--version") != 0:
        stage("tools", "unavailable", "Cannot start the Metal compiler")
        return finish()
    stage("tools", "passed")
    if report["generation"]["status"] != "passed":
        return finish()

    if (run("compile", *xcrun, "metal", "-c", msl, "-o", air) != 0
            or not air.is_file() or not air.stat().st_size):
        stage("compile", "failed", "Metal failed to produce AIR")
        return finish()
    if (run("link", *xcrun, "metallib", air, "-o", library) != 0
            or not library.is_file() or library.read_bytes()[:4] != b"MTLB"):
        stage("compile", "failed", "No linked Metal library with MTLB signature")
        return finish()
    stage("compile", "passed")

    if os.environ.get("SLANG_METAL_RUN") != "1":
        stage("runtime", "unavailable", "Execution disabled; set SLANG_METAL_RUN=1 for the trusted fixture")
        return finish()
    if run("find-clang", *xcrun, "--find", "clang") != 0:
        stage("runtime", "unavailable", "Cannot locate clang")
        return finish()
    runner = directory / "check-fill"
    helper = Path(__file__).with_name("macos") / "check_fill.m"
    if run("build-runner", *xcrun, "clang", "-fobjc-arc", helper, "-framework", "Foundation",
           "-framework", "Metal", "-o", runner) != 0:
        stage("runtime", "failed", "Could not build the readback test")
        return finish()
    code = run("dispatch", runner, library)
    if code == 77:
        stage("runtime", "unavailable", "No default Metal device")
    elif code == 0 and "Readback matched" in report["commands"]["dispatch"]["stdout"]:
        stage("runtime", "passed")
    else:
        stage("runtime", "failed", "Dispatch or readback failed")
    return finish()
