"""Check freshly emitted Slang headers, SPIR-V assembly and VM framing without dispatch."""

import argparse
import json
from pathlib import Path
import re
import shutil

if __package__:
    from .commands import invoke
    from .vm import kernel_size
else:
    from commands import invoke
    from vm import kernel_size


VERSION = "2026.22"
FIXTURES = Path(__file__).with_name("specialized")
COMPUTE = ("sequence.slang", "-entry", "main", "-stage", "compute")


def check_vm(data):
    """Check only the compute fixture's 2026.22 container and nested chunk boundaries."""
    size = kernel_size(data, len(data))
    if data[28 + size:] != b"SVCS" + bytes(8):
        raise ValueError("bad kernel length or VM trailer")
    module = data[28:28 + size]

    def chunk(offset, tag, limit):
        start = offset + 8
        end = start + int.from_bytes(module[offset + 4:start], "little")
        if module[offset:offset + 4] != tag or end > limit:
            raise ValueError(f"invalid {tag!r} chunk at {offset}")
        return module[start:end], end

    riff, end = chunk(0, b"RIFF", size)
    if end != size or not riff.startswith(b"smod" + bytes(4)):
        raise ValueError("wrong module type or RIFF length")
    # Slang aligns chunk headers to eight bytes relative to the RIFF start.
    name, end = chunk(16, b"name", size)
    digest, end = chunk((end + 7) & ~7, b"SHA1", size)
    if name != b"kernels" or len(digest) != 20:
        raise ValueError("wrong kernel module metadata")
    for tag in (b"fdep", b"ir  ", b"ast "):
        offset = (end + 7) & ~7
        section, end = chunk(offset, b"LIST", size)
        if section[:4] != tag:
            raise ValueError(f"missing {tag!r} section")
        if tag == b"fdep":
            if section != tag:
                raise ValueError("unexpected file dependencies")
            continue
        payload, inner_end = chunk(offset + 16, tag, end)
        if (inner_end != end or not payload.startswith(b"\xabfossil 100\xbb\r\n\x1a\n")
                or int.from_bytes(payload[16:20], "little") != len(payload)):
            raise ValueError(f"invalid {tag!r} fossil envelope")
    if end != size:
        raise ValueError("trailing module data")


def vm(directory, run):
    run("vm", *COMPUTE, "-target", "slangvm", "-o", "sequence.slangvm")
    data = (directory / "sequence.slangvm").read_bytes()
    check_vm(data)
    corrupted = data[:32] + bytes(4) + data[36:]
    (directory / "invalid.slangvm").write_bytes(corrupted)
    try:
        check_vm(corrupted)
    except ValueError as error:
        return f"VM framing passed; rejected zero RIFF length: {error}"
    raise ValueError("accepted corrupted VM container")


def assembly(directory, run):
    run("asm", *COMPUTE, "-target", "spirv-asm", "-o", "sequence.spvasm")
    text = (directory / "sequence.spvasm").read_text(encoding="utf-8")
    if text.count("OpIMul %uint ") != 1 or "OpExecutionMode %main LocalSize 4 1 1" not in text:
        raise ValueError("unexpected compute assembly")
    invalid = text.replace("OpIMul %uint ", "OpIMul %v3uint ")
    (directory / "invalid.spvasm").write_text(invalid, encoding="utf-8")
    for name in ("sequence", "invalid"):
        env = ("--target-env", "vulkan1.2")
        run(f"{name}-as", *env, f"{name}.spvasm", "-o", f"{name}.spv", tool="spirv-as")
        run(f"{name}-val", *env, f"{name}.spv", tool="spirv-val",
            reject="same dimension" if name == "invalid" else None)
    return "Vulkan 1.2 validation passed; rejected vector result for scalar multiplication"


def header(directory, run, target):
    name = f"interface.{target}"
    run(target, "interface.slang", "-target", target, "-o", name)
    if not (directory / name).stat().st_size:
        raise ValueError(f"empty {name}")
    flags = ["-std=c++17", "-fsyntax-only"]
    if target == "cuh":
        # Isolate the generated declarations from the CUDA SDK-dependent prelude.
        text = (directory / name).read_text(encoding="utf-8")
        declarations, count = re.subn(
            r'^#include "[^"\n]*slang-cuda-prelude\.h"$',
            "using uint = unsigned int;\n#define __device__ __attribute__((device))",
            text, flags=re.MULTILINE,
        )
        if count != 1:
            raise ValueError("expected one CUDA prelude")
        (directory / "declarations.cuh").write_text(declarations, encoding="utf-8")
        flags.extend(["-x", "cuda", "--cuda-device-only", "-nocudainc", "-nocudalib"])
    run(f"{target}-layout", *flags, "-DCOUNT_OFFSET=4", "check.cpp", tool="clang++")
    run(f"{target}-wrong", *flags, "-DCOUNT_OFFSET=0", "check.cpp", tool="clang++",
        reject="unexpected count offset")
    scope = "CUDA declarations with stub prelude" if target == "cuh" else "C++ header"
    return f"{scope}: layout and signature passed; rejected wrong field offset"


def collect(slangc, directory):
    directory.mkdir(parents=True, exist_ok=True)
    if any(directory.iterdir()):
        raise ValueError("expected an empty output directory")
    for source in (FIXTURES / "interface.slang", FIXTURES / "check.cpp",
                   FIXTURES.parent / "wgsl" / "sequence.slang"):
        shutil.copyfile(source, directory / source.name)
    commands = {}

    def run(key, *args, tool=None, reject=None):
        result, log = invoke(directory, key, tool or slangc.resolve(), *args)
        commands[key] = result
        if reject:
            result["expectedDiagnostic"] = reject
            if result.get("exitCode") != 1 or not any(
                "error:" in line and reject in line for line in log.splitlines()
            ):
                raise ValueError(f"expected rejection containing {reject!r}; see {key}.log")
        elif result["status"] != "passed":
            raise ValueError(f"{key} failed; see {key}.log")
        return log

    version = run("version", "-version")
    if version != VERSION:
        raise ValueError(f"expected Slang {VERSION}, got {version!r}")
    for tool in ("clang++", "spirv-as", "spirv-val"):
        commands[tool], _ = invoke(directory, tool, tool, "--version")
    checks = {}
    for target in ("hpp", "cuh", "spirv-asm", "slangvm"):
        try:
            if target in ("hpp", "cuh"):
                detail = header(directory, run, target)
            elif target == "spirv-asm":
                detail = assembly(directory, run)
            else:
                detail = vm(directory, run)
            checks[target] = {"status": "passed", "detail": detail}
        except (ValueError, OSError) as error:
            checks[target] = {"status": "failed", "detail": str(error)}
    report = {"compilerVersion": version, "checks": checks, "commands": commands}
    (directory / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    return checks


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--slangc", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        results = collect(args.slangc, args.output)
    except (ValueError, OSError) as error:
        parser.error(str(error))
    print(json.dumps(results, indent=2))
    raise SystemExit(int(any(item["status"] != "passed" for item in results.values())))
