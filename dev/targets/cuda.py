"""Independent checks for freshly collected, trusted Slang fill artifacts."""

import os
from pathlib import Path
import re
import shutil
import sys

if __package__:
    from .commands import invoke
else:
    from commands import invoke


def phase(status, reason):
    return {"status": status, "reason": reason}


def read_artifact(path):
    with path.open("rb") as stream:
        data = stream.read(4 * 1024 * 1024 + 1)
    if not data or len(data) > 4 * 1024 * 1024:
        raise ValueError(f"Empty or oversized {path.name}")
    return data


def check_ptx(data):
    # Slang's fill kernel has no arguments; the two pointers after the
    # structured buffer descriptor live in the same constant memory block.
    text = re.sub(rb"//[^\n]*|/\*.*?\*/", b"", data, flags=re.S)
    target = re.search(rb"(?m)^\s*\.target\s+sm_(\d{2,3})\b", text)
    if (not target or not re.search(rb"\.entry\s+main_0\s*\(\s*\)", text)
            or not re.search(rb"\.const\s+\.align\s+\d+\s+\.b8\s+SLANG_globalParams\[32\]", text)):
        raise ValueError("Expected PTX target, main_0() and 32-byte SLANG_globalParams")
    return max(75, int(target[1]))


def validate(directory, commands, name, path, tool):
    cuda = name == "cuda"
    compiler = "nvcc" if cuda else "ptxas"
    if not tool:
        return phase("unavailable", f"{compiler} not found on PATH")
    if not path.is_file():
        return phase("unavailable", f"No generated {path.name} for {compiler}")
    # NVRTC emits a terminating NUL. A control appended after it is invisible to ptxas.
    data = read_artifact(path).removesuffix(b"\0")
    if b"\0" in data:
        raise ValueError(f"Embedded NUL in {path.name}")
    if cuda:
        flags = ["--ptx", "--std=c++17"]
        product = directory / "nvcc.ptx"
        corruption = b"\n#error SLANG_INVALID_CUDA\n"
        diagnostic = "SLANG_INVALID_CUDA"
    else:
        flags = [f"--gpu-name=sm_{check_ptx(data)}"]
        product = directory / "assembled.cubin"
        corruption = b"\n.visible .entry negative() { invalid_slang_ptx; ret; }\n"
        diagnostic = "invalid_slang_ptx"

    def run(key, source, output):
        result, log = invoke(directory, key, tool, *flags, source, "-o", output.name)
        commands[key] = result
        return result, log

    result, _ = run(compiler, path, product)
    if result["status"] != "passed":
        return phase("failed", result.get("reason") or f"{compiler} rejected {path.name}")
    output = read_artifact(product)
    if cuda:
        check_ptx(output)
    elif len(output) < 64 or output[:6] != b"\x7fELF\x02\x01" or output[18:20] != b"\xbe\x00":
        return phase("failed", "ptxas produced no 64-bit CUDA ELF")

    bad = directory / (compiler + "-negative" + path.suffix)
    bad.write_bytes(data + corruption)
    negative = directory / (compiler + "-negative" + product.suffix)
    result, log = run(compiler + "-negative", bad.name, negative)
    if (result.get("exitCode") not in (1, 255) or diagnostic not in log or negative.exists()):
        return phase("failed", f"{compiler} did not cleanly reject the negative control")
    return phase("passed", f"{compiler} accepted {path.name} and rejected the negative control")


def dispatch(directory, commands, path):
    if os.environ.get("SLANG_CUDA_RUN") != "1":
        return phase("unavailable", "Set SLANG_CUDA_RUN=1 for trusted NVIDIA device readback")
    helper = Path(__file__).resolve().with_name("cuda") / "readback.py"
    result, log = invoke(directory, "dispatch", sys.executable, "-I", "-B", helper, path)
    commands["dispatch"] = result
    if result.get("exitCode") == 77:
        return phase("unavailable", log or "No CUDA device")
    if result["status"] != "passed" or log != "tile: 2 3 4 5 6 7":
        return phase("failed", result.get("reason") or "CUDA readback failed; see dispatch.log")
    return phase("passed", log)


def compile_outputs(directory, commands):
    for suffix in ("cu", "cuh"):
        path = directory.parent / "common" / f"fill.{suffix}"
        if not path.is_file():
            return phase("unavailable", f"No generated {path.name}")
        read_artifact(path)
    helper = Path(__file__).resolve().with_name("cuda") / "compile.py"
    result, log = invoke(directory, "nvrtc", sys.executable, "-I", "-B", helper)
    commands["nvrtc"] = result
    if result.get("exitCode") == 77:
        return phase("unavailable", log or "No CUDA 12 NVRTC")
    if result["status"] != "passed":
        return phase("failed", "NVRTC source/header check failed; see nvrtc.log")
    check_compilation(directory, log)
    return phase("passed", "NVRTC compiled fill.cu and fill.cuh and rejected both invalid strides")


def check_compilation(directory, log):
    check_ptx(read_artifact(directory / "cu.ptx"))
    if b".entry checkHeader(" not in read_artifact(directory / "cuh.ptx"):
        raise ValueError("missing CUDA header consumer")
    for suffix in ("cu", "cuh"):
        if f"fill.{suffix} compiled and rejected invalid stride" not in log.splitlines():
            raise ValueError(f"missing NVRTC control for {suffix}")


def probe(slangc: Path, output: Path, source: Path) -> dict:
    """Run after common collection in the same fresh, trusted output directory."""
    directory = output.resolve() / "cuda"
    directory.mkdir(parents=True)
    common = directory.parent / "common"
    commands = {}
    checks = {}
    report = {"directory": "cuda", "commands": commands, "checks": checks}
    report["runtime"] = phase("unavailable", "Requires independently validated PTX")
    if not (common / source.name).is_file():
        report["validation"] = phase("unavailable", "Requires fresh common collection")
        return report
    try:
        if read_artifact(common / source.name) != read_artifact(source):
            raise ValueError("Common source differs from the trusted fixture")
    except (OSError, ValueError) as error:
        report["validation"] = phase("failed", str(error))
        return report
    ptx = common / "fill.ptx"
    try:
        checks["nvrtc"] = compile_outputs(directory, commands)
    except (OSError, ValueError) as error:
        checks["nvrtc"] = phase("failed", str(error))
    for name, tool, path in (("cuda", "nvcc", common / "fill.cu"), ("ptx", "ptxas", ptx)):
        if name == "ptx" and not path.exists() and checks["cuda"]["status"] == "passed":
            ptx = path = directory / "nvcc.ptx"
        try:
            checks[name] = validate(directory, commands, name, path, shutil.which(tool))
        except (OSError, ValueError) as error:
            checks[name] = phase("failed", str(error))
        checks[name]["input"] = path.relative_to(directory.parent).as_posix()

    statuses = {check["status"] for check in checks.values()}
    status = "failed" if "failed" in statuses else "passed" if "passed" in statuses else "unavailable"
    report["validation"] = phase(status, "; ".join(check["reason"] for check in checks.values()))
    if status == "passed" and any(checks[key]["status"] == "passed" for key in ("cuda", "ptx")):
        if checks["ptx"]["status"] != "passed":
            ptx = directory / "nvcc.ptx"
        report["runtime"] = dispatch(directory, commands, ptx)
        report["runtime"]["input"] = ptx.relative_to(directory.parent).as_posix()
    return report
