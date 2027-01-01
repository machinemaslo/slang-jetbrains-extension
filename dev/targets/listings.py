"""Compare Slang's fill listings with native dumps of the corresponding common binaries."""

import re
import shutil
from pathlib import Path

if __package__:
    from . import evidence, windows
    from .commands import invoke
else:
    import evidence
    import windows
    from commands import invoke


DUMPS = {
    "dxil": ("dxc", "-dumpbin"),
    "dxbc": ("fxc", "/dumpbin"),
    "metallib": ("xcrun", "--sdk", "macosx", "metal-objdump", "--disassemble"),
}


def body(target, text):
    text = text.strip().removesuffix("\0").strip()
    if "\0" in text:
        raise ValueError("embedded NUL in listing")
    if target == "dxil":
        markers = ("define void @main() {", '!"cs", i32 6, i32 0', "call void @dx.op.bufferStore.", "ret void")
    elif target == "dxbc":
        # FXC prints a copyright banner before the actual disassembly.
        text = re.sub(r"\AMicrosoft \(R\) Direct3D Shader Compiler [^\n]*\nCopyright [^\n]*\n", "", text).strip()
        markers = ("cs_5_0", "dcl_thread_group 1, 1, 1", "dcl_uav_structured u0, 24", "store_structured", "ret")
    else:
        # metal-objdump includes a different temporary input path on each invocation.
        _, separator, text = text.partition("file format metallib")
        if not separator:
            raise ValueError("missing Metal dump header")
        markers = ("define void @main_0(", "!air.kernel =", "store float", "ret void")
    for marker in markers:
        if marker not in text:
            raise ValueError(f"{target} listing lacks {marker}")
    return text


def inspect(directory, target):
    binary = directory / f"fill.{target}"
    if target == "metallib":
        data = binary.read_bytes()
        if len(data) < 88 or data[:4] != b"MTLB" or int.from_bytes(data[16:24], "little") != len(data):
            raise ValueError("invalid MTLB header or length")
    else:
        windows._inspect(binary, target)
    return body(target, (directory / f"{target}.validation.log").read_text(encoding="utf-8"))


def compare(directory, target, binary):
    if binary["status"] != "passed":
        return {"status": "skipped", "reason": "no validated native dump"}
    try:
        expected = inspect(directory, target)
        actual = body(target, (directory / f"fill.{target}-asm").read_text(encoding="utf-8"))
        if expected != actual:
            raise ValueError(f"{target} assembly differs from native dump")
    except (OSError, ValueError) as error:
        return {"status": "failed", "reason": str(error)}
    return {"status": "passed", "reference": f"{target}.validation.log"}


def dump(directory, target):
    name, *args = DUMPS[target]
    tool = shutil.which(name)
    if not tool:
        return {"status": "missing", "reason": f"{name} unavailable"}
    path = Path(tool).absolute()
    result, _ = invoke(directory, f"{target}.validation", path, *args, f"fill.{target}")
    result["sha256"] = evidence.sha256(path)
    if result["status"] == "passed":
        try:
            inspect(directory, target)
        except (OSError, ValueError) as error:
            result.update(status="failed", reason=str(error))
    return result
