"""Collect independently validated vertex and fragment interface fixtures."""

from pathlib import Path
import re
import shutil

if __package__:
    from . import evidence, commands
else:
    import evidence
    import commands


SOURCE = Path(__file__).with_name("stages")
NAMES = ("vertex", "matching", "mismatch")
DISASSEMBLERS = {"spirv": "spirv-dis", "dxil": "dxc", "dxbc": "fxc"}


def _spirv_interface(text, vertex, width):
    model, storage = ("Vertex", "Output") if vertex else ("Fragment", "Input")
    definitions = {}
    locations = []
    entries = []
    for line in text.splitlines():
        fields = line.split()
        if fields[:1] == ["OpEntryPoint"]:
            entries.append(fields)
        elif fields[:1] == ["OpDecorate"] and fields[2:] == ["Location", "2"]:
            locations.append(fields[1])
        elif fields[1:2] == ["="]:
            definitions[fields[0]] = fields[2:]
    if len(entries) != 1 or entries[0][1:2] != [model] or entries[0][3:4] != ['"main"']:
        return False
    if len(locations) != 1 or locations[0] not in entries[0][4:]:
        return False
    variable = definitions.get(locations[0], [])
    if variable[:1] != ["OpVariable"] or variable[2:] != [storage]:
        return False
    pointer = definitions.get(variable[1], [])
    if len(pointer) != 3 or pointer[:2] != ["OpTypePointer", storage]:
        return False
    vector = definitions.get(pointer[2], [])
    return (vector[:1] == ["OpTypeVector"] and vector[2:] == [str(width)]
            and definitions.get(vector[1]) == ["OpTypeFloat", "32"])


def _dx_interface(text, target, vertex, width):
    stage = "vs" if vertex else "ps"
    if target == "dxil":
        if f'!"{stage}", i32 6, i32 0' not in text or "define void @main(" not in text:
            return False
    elif not re.search(rf"(?m)^{stage}_5_0\s*$", text):
        return False
    section = "Output signature:" if vertex else "Input signature:"
    current = None
    for line in text.splitlines():
        row = line.lstrip(" ;/").strip()
        if row.endswith("signature:"):
            current = row
        elif current == section and row.startswith("TEXCOORD "):
            # Register zero must agree across the independently compiled stages.
            return row.split()[:6] == ["TEXCOORD", "2", "xyz"[:width], "0", "NONE", "float"]
    return False


def _validate(directory, tools, target, name, key, result):
    path = directory / f"{key}.bin"
    try:
        data = path.read_bytes()
        if target == "spirv":
            if len(data) < 20 or len(data) % 4 or not data.startswith(b"\x03\x02#\x07"):
                raise ValueError("bad SPIR-V header or length")
        elif len(data) < 32 or not data.startswith(b"DXBC") or int.from_bytes(data[24:28], "little") != len(data):
            raise ValueError("bad DirectX container header or length")
        result.update(output=path.name, sha256=evidence.sha256(path))
    except (OSError, ValueError) as error:
        result.update(status="failed", reason=str(error))
        return

    if target == "spirv":
        validation, _ = commands.invoke(directory, key + ".val", tools["spirv-val"]["path"],
                                   "--target-env", "vulkan1.2", path.name)
        result["validation"] = validation
        if validation["status"] != "passed":
            result["status"] = validation["status"]
            return
    flag = {"spirv": "--raw-id", "dxil": "-dumpbin", "dxbc": "/dumpbin"}[target]
    tool = tools[DISASSEMBLERS[target]]["path"]
    dump, text = commands.invoke(directory, key + ".dump", tool, flag, path.name)
    result.update(disassembly=dump, status=dump["status"])
    if dump["status"] != "passed":
        return
    vertex, width = name == "vertex", 3 if name == "mismatch" else 2
    valid = (_spirv_interface(text, vertex, width) if target == "spirv"
             else _dx_interface(text, target, vertex, width))
    if not valid:
        result.update(status="failed", reason=f"expected {name} interface with float{width} at index 2")


def _fixture(directory, tools, target, name):
    stage = "vertex" if name == "vertex" else "fragment"
    profile = [] if target == "spirv" else ["-profile", commands.PROFILES[target]]
    if target == "dxil":
        profile.append("-g1")  # Give DXC an embedded debug chunk to remove.
    binary = name + ".bin"
    compile_result, text = commands.invoke(directory, name + ".compile", tools["slangc"]["path"],
                                      f"../{name}.slang", "-entry", "main", "-stage", stage,
                                      "-target", target, *profile, "-o", binary)
    result = {"compile": compile_result, "status": compile_result["status"]}
    if result["status"] != "passed":
        if "failed to load downstream compiler" in text or "pass-through compiler not found" in text:
            result.update(status="missing", reason="downstream compiler unavailable")
        return result
    _validate(directory, tools, target, name, name, result)
    if result["status"] != "passed":
        return result

    key = name + ".stripped"
    output = key + ".bin"
    if target == "spirv":
        args = [tools["spirv-opt"]["path"], "--strip-debug", binary, "-o", output]
    else:
        prefix = "-" if target == "dxil" else "/"
        strip_flag = "-Qstrip_debug" if target == "dxil" else "/Qstrip_reflect"
        args = [tools[DISASSEMBLERS[target]]["path"], prefix + "dumpbin",
                strip_flag, prefix + "Fo", output, binary]
    strip, _ = commands.invoke(directory, key + ".strip", *args)
    stripped = result["stripped"] = {"strip": strip, "status": strip["status"]}
    if strip["status"] == "passed":
        _validate(directory, tools, target, name, key, stripped)
        if stripped.get("sha256") == result["sha256"]:
            stripped.update(status="failed", reason="strip produced identical bytes")
    return result


def _identity(root, name, path):
    flag = {"slangc": "-version", "fxc": "/?"}.get(name, "--version")
    info, version = commands.invoke(root, name, path, flag)
    info.update(path=str(path), version=version)
    if path.is_file():
        info["sha256"] = evidence.sha256(path)
    return info


def collect(slangc: Path, output: Path) -> dict:
    root = output / "stages"
    root.mkdir(parents=True)
    sources = {}
    for name in NAMES:
        source = SOURCE / f"{name}.slang"
        copy = root / source.name
        shutil.copyfile(source, copy)
        sources[source.name] = evidence.sha256(copy)

    slangc = slangc.absolute()
    tools = {"slangc": _identity(root, "slangc", slangc)}
    for name in (*DISASSEMBLERS.values(), "spirv-val", "spirv-opt"):
        path = shutil.which(name) or shutil.which(name, path=str(slangc.parent))
        tools[name] = _identity(root, name, Path(path).absolute() if path else slangc.parent / name)

    targets = {}
    for target in DISASSEMBLERS:
        directory = root / target
        directory.mkdir()
        fixtures = {name: _fixture(directory, tools, target, name) for name in NAMES}
        states = {fixture["status"] for fixture in fixtures.values()}
        status = next(state for state in ("failed", "missing", "passed") if state in states)
        targets[target] = {"status": status, "fixtures": fixtures}
    evidence.save(root / "report.json", {"sources": sources, "tools": tools, "targets": targets})
    return targets
