"""Independent WebGPU validation and one-workgroup compute readback."""

from pathlib import Path
import shutil
import struct
import sys

if __package__:
    from .commands import invoke
    from .replay import WGSL_WORDS
else:
    from commands import invoke
    from replay import WGSL_WORDS


FIXTURES = Path(__file__).resolve().with_name("wgsl")
EXPECTED = list(WGSL_WORDS)


def probe(slangc: Path, output: Path, source: Path) -> dict:
    # The common fill shader uses immediate_address_space, unsupported by wgpu 0.33.
    directory = output / "wgsl"
    directory.mkdir()
    for name in ("sequence.slang", "invalid.wgsl"):
        shutil.copyfile(FIXTURES / name, directory / name)
    compile_result, _ = invoke(directory, "compile", slangc.absolute(), "sequence.slang",
                               "-entry", "main", "-stage", "compute", "-target", "wgsl",
                               "-o", "sequence.wgsl")
    validation = {"status": "failed", "reason": "WGSL compilation failed or produced no shader"}
    runtime = {"status": "unavailable", "reason": "WGSL validation did not pass"}
    report = {"compile": compile_result, "validation": validation, "runtime": runtime}
    shader = directory / "sequence.wgsl"
    if compile_result["status"] == "missing":
        validation.update(status="unavailable", reason=compile_result["reason"])
        return report
    if compile_result["status"] != "passed" or not shader.is_file() or not shader.stat().st_size:
        return report

    worker, log = invoke(directory, "wgpu", sys.executable, "-IB", "-X", "utf8", FIXTURES / "worker.py")
    report["worker"] = worker
    if worker.get("exitCode") == 77 or worker["status"] == "missing":
        reason = worker.get("reason") or (log.splitlines()[-1][:512] if log else "WebGPU unavailable")
        validation.update(status="unavailable", reason=reason)
        runtime.update(reason=reason)
        return report
    if "WGSL validation passed" not in log.splitlines():
        validation.update(reason=worker.get("reason", "wgpu validation failed; see wgpu.log"))
        return report

    validation.update(status="passed", reason="wgpu created the compute pipeline and rejected invalid.wgsl")
    runtime.update(status="failed", expected=EXPECTED)
    readback = directory / "readback.bin"
    if worker["status"] != "passed":
        runtime.update(reason=worker.get("reason", "wgpu execution failed; see wgpu.log"))
    elif not readback.is_file() or readback.stat().st_size != 16:
        runtime.update(reason="missing or incorrectly sized readback")
    else:
        actual = list(struct.unpack("<4I", readback.read_bytes()))
        runtime.update(actual=actual, reason="compute readback mismatch")
        if actual == EXPECTED:
            runtime.update(status="passed", reason="all four output words matched")
    return report
