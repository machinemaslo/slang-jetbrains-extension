"""Native Windows DirectX checks for the trusted fill.comp.slang fixture."""

import hashlib
import json
import os
from pathlib import Path
import shutil
import struct
import tempfile

if __package__:
    from .commands import PROFILES, invoke
    from .evidence import sha256
else:
    from commands import PROFILES, invoke
    from evidence import sha256


def _inspect(path: Path, target: str) -> dict:
    """Check container bounds and the executable program, not just the shared DXBC magic."""
    data = path.read_bytes()
    if len(data) < 32 or data[:4] != b"DXBC":
        raise ValueError("missing DXBC container header")
    version, size, count = struct.unpack_from("<III", data, 20)
    if version != 1 or size != len(data) or not 0 < count <= (size - 32) // 4:
        raise ValueError("invalid container size, version or part count")
    end = 32 + count * 4
    parts = []
    programs = []
    for offset in sorted(struct.unpack_from(f"<{count}I", data, 32)):
        if offset < end or offset + 8 > size:
            raise ValueError("overlapping or truncated part")
        name, length = struct.unpack_from("<4sI", data, offset)
        end = offset + 8 + length
        if end > size:
            raise ValueError("part exceeds container")
        parts.append(name.decode("ascii"))
        if name in (b"DXIL", b"SHEX", b"SHDR"):
            programs.append((name, data[offset + 8:end]))
    if len(programs) != 1:
        raise ValueError("expected one executable program")
    name, program = programs[0]
    if len(program) < 8:
        raise ValueError("truncated program")
    token, words = struct.unpack_from("<II", program)
    major = 6 if target == "dxil" else 5
    if token != (5 << 16 | major << 4) or words * 4 != len(program):
        raise ValueError("wrong compute profile or program length")
    if target == "dxil":
        if name != b"DXIL" or len(program) < 24 or program[8:12] != b"DXIL":
            raise ValueError("missing DXIL program header")
        start, length = struct.unpack_from("<II", program, 16)
        start += 8  # Relative to the bitcode header.
        if start < 24 or length < 4 or start + length > len(program) or program[start:start + 4] != b"BC\xc0\xde":
            raise ValueError("invalid DXIL bitcode range or signature")
    elif name != b"SHEX" or words <= 2:
        raise ValueError("missing SM5 bytecode")
    return {"status": "passed", "sha256": hashlib.sha256(data).hexdigest(), "bytes": size,
            "parts": parts, "profile": f"cs_{major}_0"}


def probe(slangc: Path, output: Path, source: Path) -> dict:
    if os.name != "nt":
        return {"status": "missing", "reason": "requires native Windows"}
    output.mkdir(parents=True, exist_ok=True)
    output = Path(tempfile.mkdtemp(prefix="directx-", dir=output)).resolve()
    slangc, source = slangc.resolve(), source.resolve()
    results = {"directory": output.name}

    def run(key, *args):
        result, text = invoke(output, key, *args)
        results[key] = result
        return result, text

    run("slang_version", slangc, "-version")
    helper = output / "warp.exe"
    cpp = Path(__file__).resolve().with_suffix("") / "warp.cpp"
    build, _ = run("warp_build", "cl.exe", "/nologo", "/EHsc", "/std:c++17", "/W4", cpp,
                   "/Fe:warp.exe", "/link", "d3d11.lib", "d3d12.lib", "dxgi.lib")
    invalid = output / "invalid.hlsl"
    invalid.write_text("[numthreads(1,1,1)] void main() { unknownIdentifier = 1; }\n", encoding="ascii")
    for target, api, compiler in (("dxbc", "d3d11", "fxc"), ("dxil", "d3d12", "dxc")):
        profile = PROFILES[target]
        binary = output / f"fill.{target}"
        compilation, text = run(f"{target}_compile", slangc, source, "-entry", "main", "-stage", "compute",
                                "-target", target, "-profile", profile, f"-get-{compiler}-path", "-o", binary)
        compilation["downstream"] = compiler
        prefix = f"{compiler} path: "
        paths = [Path(line.removeprefix(prefix)) for line in text.splitlines() if line.startswith(prefix)]
        if len(paths) == 1 and paths[0].is_absolute() and paths[0].is_file():
            results[f"{target}_identity"] = {"status": "passed", "path": str(paths[0]), "sha256": sha256(paths[0])}
        if compilation["status"] == "failed" and any(message in text.lower() for message in (
                "pass-through compiler not found", "failed to load downstream compiler", "could not load downstream compiler",
                "failed to load dynamic library", "could not find downstream compiler",
                f"could not load {compiler}", f"failed to load {compiler}")):
            compilation["status"] = "missing"
        artifact = {"status": "missing", "reason": "compilation unavailable"}
        if compilation["status"] == "passed":
            try:
                artifact = _inspect(binary, target)
            except (OSError, ValueError) as error:
                artifact = {"status": "failed", "reason": str(error)}
        results[f"{target}_artifact"] = artifact
        ready = artifact["status"] == "passed"
        dump = f"{target}_dump"
        if ready:
            tool = shutil.which(compiler + ".exe") or slangc.parent / (compiler + ".exe")
            dumped, listing = run(dump, tool, "-dumpbin" if compiler == "dxc" else "/dumpbin", binary)
            marker = "define void @main(" if compiler == "dxc" else "cs_5_0"
            if dumped["status"] == "passed" and marker not in listing:
                dumped.update(status="failed", reason=f"disassembly lacks {marker}")
            negative, diagnostic = invoke(output, f"{target}_negative", tool, "-T", profile.replace("sm_", "cs_"),
                                          "-E", "main", invalid)
            rejected = negative.get("exitCode", 0) != 0 and "unknownIdentifier" in diagnostic
            results[f"{target}_rejection"] = {"status": "passed" if rejected else "failed", "compile": negative}
        else:
            results[dump] = {"status": "missing", "reason": "no checked artifact"}

        capability, dispatch = f"{api}_warp", f"{api}_dispatch"
        results[dispatch] = {"status": "missing", "reason": "requires WARP and a checked artifact"}
        if build["status"] != "passed":
            results[capability] = {"status": "missing", "reason": "helper unavailable"}
            continue
        args = [helper, api]
        if ready:
            args.append(binary)
        execution, text = run(capability, *args)
        if "WARP_READY" in text.splitlines():
            results[capability] = {"status": "passed", "log": execution["log"]}
            if ready:
                results[dispatch] = execution
                if "READBACK_OK" not in text.splitlines():
                    execution.update(status="failed", reason="no verified readback")
        elif execution.get("exitCode") == 2:
            execution["status"] = "missing"
        elif execution["status"] != "missing":
            execution["status"] = "failed"

    helper.unlink(missing_ok=True)
    (output / "warp.obj").unlink(missing_ok=True)
    (output / "windows.json").write_text(json.dumps(results, indent=2), encoding="utf-8")
    return results
