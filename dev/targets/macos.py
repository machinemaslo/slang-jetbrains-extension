"""Generate MSL and independently check the fill fixture on native macOS."""

import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile


FILL_SHA256 = "af2d0fe88802bf630c5b4f49660535696d77269b9aa1e17c91d133a7e0fc4068"


def _layout(path):
    reflection = json.loads(path.read_text(encoding="utf-8"))
    entry, = reflection["entryPoints"]
    if (entry["name"], entry["stage"], entry["threadGroupSize"]) != ("main", "compute", [1, 1, 1]):
        raise ValueError("Expected main compute with one thread")
    expected = {
        "tiles": (0, 24, [("scale", 0, 4), ("tint", 4, 16), ("weight", 20, 4)]),
        "settings": (1, 8, [("scale", 0, 4), ("weight", 4, 4)]),
        "material": (2, 16, [("color", 0, 16)]),
    }
    buffers = {}
    for param in reflection["parameters"]:
        name = param["name"]
        slot, size, fields = expected[name]
        binding = param["binding"]
        if name in buffers or (binding["kind"], binding["index"]) != ("constantBuffer", slot):
            raise ValueError(f"Unexpected binding for {name}")
        resource = param["type"]
        if name == "tiles":
            if (resource["kind"], resource["baseShape"], resource["access"]) != (
                    "resource", "structuredBuffer", "readWrite"):
                raise ValueError("Expected writable structured tiles")
            record = resource["resultType"]
        else:
            if resource["kind"] != "constantBuffer":
                raise ValueError(f"Expected constant buffer {name}")
            record = resource["elementType"]
        actual = [(field["name"], field["binding"]["offset"], field["binding"]["size"])
                  for field in record["fields"]]
        sizes = [item["value"] for item in record["sizes"] if item["kind"] == "uniform"]
        if actual != fields or sizes != [size]:
            raise ValueError(f"Unexpected {name} layout: {actual}, sizes {sizes}")
        buffers[name] = {"index": slot, "size": size, "offsets": {key: offset for key, offset, _ in actual}}
    if buffers.keys() != expected.keys():
        raise ValueError("Missing fill buffers")
    return buffers


def probe(slangc: Path, output: Path, source: Path, *, common=None) -> dict:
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

    def reject(name, marker, artifact, *args):
        code = run(name, *args, "-o", artifact)
        log = report["commands"][name]
        # Slang 2026.22 returns -1 (255 on POSIX) for E38000.
        rejected = code is not None and (0 < code < 126 or (name == "negative-entry" and code == 255))
        if (rejected and not artifact.exists()
                and any("error" in line.lower() and marker in line
                        for line in (log["stderr"] + "\n" + log["stdout"]).splitlines())):
            stage(name, "passed")
        else:
            stage(name, "failed", f"Expected diagnostic for {marker} and no output")

    def finish():
        (directory / "check-fill").unlink(missing_ok=True)
        for file in directory.iterdir():
            if file.is_file():
                report.setdefault("sha256", {})[file.name] = hashlib.sha256(file.read_bytes()).hexdigest()
        (output / "macos.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        return report

    msl = directory / "fill.metal"
    reflection = directory / "fill.reflection.json"
    air = directory / "fill.air"
    library = directory / "fill.metallib"
    stage("compile", "unavailable", "Requires generated MSL and Apple's Metal toolchain")
    stage("runtime", "unavailable", "Requires a compiled Metal library")
    stage("layout", "unavailable", "Requires generated Metal reflection")
    stage("negative-entry", "unavailable", "Requires successful Slang generation")
    stage("negative-metal", "unavailable", "Requires successful Metal compilation")
    if not shutil.which(str(slangc)):
        stage("generation", "unavailable", "slangc not executable")
    else:
        # Compile the exact bytes checked for dispatch, even if the original changes.
        if source.is_file():
            data = source.read_bytes()
            report["sourceSha256"] = hashlib.sha256(data).hexdigest()
            if report["sourceSha256"] == FILL_SHA256:
                source = directory / "fill.comp.slang"
                source.write_bytes(data)
        run("slang-version", slangc, "-version")
        code = run("generate", slangc, source, "-entry", "main", "-stage", "compute",
                   "-target", "metal", "-reflection-json", reflection, "-o", msl)
        if code == 0 and msl.is_file() and "kernel" in msl.read_text(errors="replace"):
            stage("generation", "passed")
            try:
                buffers = _layout(reflection)
            except (OSError, ValueError, TypeError, KeyError) as error:
                stage("layout", "failed", str(error))
            else:
                stage("layout", "passed")
                report["layout"]["buffers"] = buffers
            reject("negative-entry", "missingMetalEntry", directory / "missing.metal",
                   slangc, source, "-entry", "missingMetalEntry", "-stage", "compute", "-target", "metal")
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

    if common is not None:
        # Only fresh collection supplies common; standalone probe never picks up adjacent binaries.
        expected = msl.read_bytes().replace(str(source).encode(), source.name.encode())
        msl = common / "fill.metal"
        if not msl.is_file() or msl.read_bytes() != expected:
            stage("compile", "failed", "Common Metal source differs from native generation")
            return finish()
        stage("library-runtime", "unavailable", "Requires successful Apple-linked readback")
    if (run("compile", *xcrun, "metal", "-c", msl, "-o", air) != 0
            or not air.is_file() or not air.stat().st_size):
        stage("compile", "failed", "Metal failed to produce AIR")
        return finish()
    if (run("link", *xcrun, "metallib", air, "-o", library) != 0
            or not library.is_file() or library.read_bytes()[:4] != b"MTLB"):
        stage("compile", "failed", "No linked Metal library with MTLB signature")
        return finish()
    invalid = directory / "invalid.metal"
    invalid.write_bytes(msl.read_bytes() + b'\nstatic_assert(sizeof(float4) == 12, "invalidMetalLayout");\n')
    reject("negative-metal", "invalidMetalLayout", directory / "invalid.air",
           *xcrun, "metal", "-c", invalid)
    failed = [key for key in ("layout", "negative-entry", "negative-metal") if report[key]["status"] != "passed"]
    if failed:
        stage("compile", "failed", "Failed checks: " + ", ".join(failed))
        return finish()
    stage("compile", "passed")

    if os.environ.get("SLANG_METAL_RUN") != "1":
        stage("runtime", "unavailable", "Execution disabled; set SLANG_METAL_RUN=1 for the trusted fixture")
        return finish()
    if report.get("sourceSha256") != FILL_SHA256:
        stage("runtime", "failed", "Refusing dispatch: fill fixture SHA-256 mismatch")
        return finish()
    clang = run("find-clang", *xcrun, "--find", "clang")
    if clang is None or clang < 0:
        stage("runtime", "failed", "Could not complete clang discovery")
        return finish()
    if clang != 0:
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
    elif code == 0 and "Readback matched" in report["commands"]["dispatch"]["stdout"].splitlines():
        stage("runtime", "passed")
        if common is not None:
            code = run("dispatch-library", runner, common / "fill.metallib")
            if code == 0 and "Readback matched" in report["commands"]["dispatch-library"]["stdout"].splitlines():
                stage("library-runtime", "passed")
            else:
                stage("library-runtime", "failed", "Slang metallib dispatch or readback failed")
    else:
        stage("runtime", "failed", "Dispatch or readback failed")
    return finish()
