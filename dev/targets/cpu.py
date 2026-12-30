"""Trusted Linux collection only. Never build a runner from bundle contents."""

from pathlib import Path
import shutil
import sys

if __package__:
    from . import evidence
    from .commands import invoke
else:
    import evidence
    from commands import invoke


FIXTURES = Path(__file__).with_name("cpu")
FIELDS = ("scale", "tint", "weight")


def layout(path):
    parameters = evidence.load(path)["parameters"]
    tiles, = (item for item in parameters if item["name"] == "tiles")
    record = tiles["type"]["resultType"]
    size, = (item for item in record["sizes"] if item["kind"] == "uniform")
    fields = record["fields"]
    if tuple(field["name"] for field in fields) != FIELDS:
        raise ValueError("unexpected tiles fields")
    return size["value"], tuple(field["binding"]["offset"] for field in fields)


def assertions(size, offsets):
    if any(type(n) is not int or n < 0 for n in (size, *offsets)):
        raise ValueError("expected integer size and offsets")
    lines = ["#include <cstddef>", f"static_assert(sizeof(Tile_0) == {size});"]
    for field, offset in zip(FIELDS, offsets, strict=True):
        lines.append(f"static_assert(offsetof(Tile_0, {field}_0) == {offset});")
    return "\n".join(lines) + "\n"


def status(state, reason):
    return {"status": state, "reason": reason}


def check(directory, commands, name, *args, rejection=None):
    result, text = invoke(directory, name, *args)
    commands[name] = result
    if result["status"] == "missing":
        return status("unavailable", result["reason"])
    if rejection:
        result["expectedDiagnostic"] = rejection
        if result.get("exitCode") == 1 and rejection in text:
            result.update(status="passed", reason=f"{name} rejected as expected")
            return status("passed", result["reason"])
        result["status"] = "failed"
        return status("failed", f"expected rejection containing {rejection!r}; see {name}.log")
    if result["status"] != "passed":
        return status("failed", result.get("reason", f"{name} failed; see {name}.log"))
    return status("passed", f"{name} succeeded")


def verify_llvm(common, directory, commands):
    ir = common / "fill.ll"
    if not ir.is_file():
        return status("unavailable", "no common llvm-shader-ir artifact")
    if b"define void @main_Group(" not in ir.read_bytes():
        return status("failed", "missing LLVM main_Group definition")
    args = ("opt", "-passes=verify", "-disable-output")
    positive = check(directory, commands, "llvm", *args, "../common/fill.ll")
    if positive["status"] != "passed":
        return positive
    shutil.copyfile(FIXTURES / "invalid.ll", directory / "invalid.ll")
    negative = check(directory, commands, "invalid-ir", *args, "invalid.ll", rejection="does not dominate")
    if negative["status"] != "passed":
        return negative
    return status("passed", "LLVM shader verified, invalid dominance rejected")


def build(slangc, common, directory, commands):
    # Reproduce the common recipe in a private directory. Only freshly emitted
    # code and the checked-in runner become compiler inputs.
    source = evidence.SOURCE
    shutil.copyfile(source, directory / source.name)
    generated = check(directory, commands, "generate", slangc.absolute(), source.name,
                      "-entry", "main", "-stage", "compute", "-target", "cpp",
                      "-o", "fill.cpp", "-reflection-json", "cpp.artifact.json")
    if generated["status"] != "passed":
        return generated
    for name in ("fill.cpp", "cpp.artifact.json"):
        if (directory / name).read_bytes() != (common / name).read_bytes():
            return status("failed", f"{name} differs from fresh generation")
    size, offsets = layout(directory / "cpp.artifact.json")
    (directory / "abi.h").write_text(assertions(size, offsets), encoding="utf-8")
    shutil.copyfile(FIXTURES / "check_fill.cpp", directory / "check_fill.cpp")
    args = ("clang++", "-std=c++17", "check_fill.cpp")
    compiled = check(directory, commands, "build", *args, "-o", "check-fill")
    if compiled["status"] != "passed":
        return compiled
    negative = check(directory, commands, "invalid-abi", *args, "-fsyntax-only", "-DWRONG_STRIDE",
                     rejection="incorrect Tile stride")
    if negative["status"] != "passed":
        return negative
    return status("passed", f"Tile size {size}, offsets {offsets}; incorrect stride rejected")


def dispatch(directory, commands):
    negative = check(directory, commands, "empty-dispatch", "./check-fill", "--empty",
                     rejection="readback mismatch")
    if negative["status"] != "passed":
        return negative
    result = check(directory, commands, "dispatch", "./check-fill")
    if result["status"] == "passed":
        if (directory / "dispatch.log").read_bytes() != evidence.replay.CPU_READBACK:
            return status("failed", "unexpected readback; see dispatch.log")
        return status("passed", "six floats matched, guard intact, empty dispatch rejected")
    return result


def probe(slangc: Path, output: Path, source: Path) -> dict:
    """Run after common collection and before writing the bundle manifest."""
    report = {"commands": {}}
    commands = report["commands"]
    common = output / "common"
    directory = output / "cpu"
    report["runtime"] = status("unavailable", "requires successful C++ ABI validation")
    if sys.platform != "linux":
        report["validation"] = report["llvm"] = status("unavailable", "requires Linux")
        return report
    if (source.absolute() != evidence.SOURCE or output.is_symlink() or common.is_symlink()
            or (output / "manifest.json").exists() or directory.exists()):
        report["validation"] = report["llvm"] = status("failed", "requires fresh collection of trusted fill")
        return report
    if not common.is_dir():
        report["validation"] = report["llvm"] = status("unavailable", "requires common collection")
        return report
    directory.mkdir(mode=0o700)
    try:
        report["llvm"] = verify_llvm(common, directory, commands)
    except OSError as error:
        report["llvm"] = status("failed", str(error))
    try:
        report["abi"] = build(slangc, common, directory, commands)
        if report["abi"]["status"] == "passed":
            report["runtime"] = dispatch(directory, commands)
    except (OSError, ValueError, KeyError, TypeError) as error:
        report["runtime" if "abi" in report else "abi"] = status("failed", str(error))
    finally:
        (directory / "check-fill").unlink(missing_ok=True)
    checks = (report["abi"], report["llvm"])
    state = next(s for s in ("failed", "unavailable", "passed") if any(c["status"] == s for c in checks))
    report["validation"] = status(state, "; ".join(c["reason"] for c in checks))
    return report
