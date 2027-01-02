"""Compile trusted safety controls offline. Never dispatch an invalid shader."""

from dataclasses import asdict
from hashlib import sha256
from itertools import product
import json
from pathlib import Path
import platform
import re
import subprocess
import sys
import tempfile
import time

from . import coverage, safety_controls, toolchains
from .workgroup import Write, inspect_write, require


SOURCE = """RWStructuredBuffer<uint> outputData;
groupshared uint values[32];
[shader("compute")] [numthreads(64,1,1)]
void main(uint i : SV_GroupIndex) {
    if (i < 64) values[i] = i + 1;
    GroupMemoryBarrierWithGroupSync();
    outputData[i] = values[i & 31];
}
"""
LOCAL = """RWStructuredBuffer<uint> outputData;
[shader("compute")] [numthreads(1,1,1)]
void main(uint3 tid : SV_DispatchThreadID) {
    uint values[4] = { 11,12,13,14 };
    uint i = tid.x & 3;
    outputData[tid.x] = values[i];
}
"""
OPTIMIZATIONS = ("", "-O0", "-O1", "-O2", "-O3")
DEBUG = ("", "-g0", "-g1", "-g2", "-g3")
SOURCES = {"hlsl": "hlsl", "glsl": "glsl", "wgsl": "wgsl", "cuda": "cu", "metal": "metal"}
TOOLS = ("spirv-val", "spirv-as", "clang++", "opt", "glslangValidator", "naga", "dxc")
LOCAL_OUTPUTS = (("cpp", "cpp"), ("llvm-shader-ir", "ll"), ("spirv-asm", "asm"))


def expected(limit, debug):
    return Write(64, 32, tuple(range(32, limit)), (5, 17) if debug in DEBUG[2:] else None)


def run_command(directory, *command):
    start = time.perf_counter_ns()
    result = subprocess.run(command, cwd=directory, timeout=30, capture_output=True)
    elapsed = time.perf_counter_ns() - start
    if result.returncode:
        raise ValueError(f"{command}: exit {result.returncode}: {(result.stderr or result.stdout)[:1024]!r}")
    return elapsed


def compile_fixture(compiler, directory, source, target, suffix, opt, debug):
    path = directory / "input.slang"
    path.write_bytes(source.encode())
    output = directory / f"shader.{suffix}"
    output.unlink(missing_ok=True)
    flags = ["-profile", "spirv_1_5"] if target in ("spirv", "spirv-asm") else []
    if target in ("dxil", "dxil-asm"):
        flags = ["-profile", "sm_6_6"]
    flags.extend(filter(None, (opt, debug)))
    elapsed = run_command(directory, compiler, path, "-entry", "main", "-stage", "compute",
                          "-target", target, *flags, "-o", output)
    require(output.is_file() and 0 < output.stat().st_size <= 1024 * 1024, f"{target}: invalid output")
    row = {"target": target, "optimization": opt, "debug": debug, "compilerNs": elapsed,
           "source": sha256(source.encode()).hexdigest(), "artifact": sha256(output.read_bytes()).hexdigest(),
           "bytes": output.stat().st_size}
    return path, output, row


def rejected(binary, path, source):
    try:
        inspect_write(binary, str(path), source)
    except ValueError:
        return
    raise ValueError("accepted an unsupported or ambiguous workgroup write")


def check_spirv(compiler, directory, limit, opt, debug):
    source = SOURCE.replace("i < 64", f"i < {limit}")
    path, output, row = compile_fixture(compiler, directory, source, "spirv", "spv", opt, debug)
    row["validatorNs"] = run_command(directory, "spirv-val", "--target-env", "vulkan1.2", output)
    binary = output.read_bytes()
    start = time.perf_counter_ns()
    actual = inspect_write(binary, str(path), source)
    row["analysisNs"] = time.perf_counter_ns() - start
    require(actual == expected(limit, debug), f"{row}: incorrect store evidence: {actual}")
    rejected(binary[:-4], path, source)
    if actual.location:
        rejected(binary, directory / "other.slang", source)
        rejected(binary, path, "\n" + source)
        rejected(binary, path, source.replace("values[i] =", "values[i] = values[i] ="))
    return dict(row, limit=limit, write=asdict(actual))


def location_controls(compiler, directory):
    variants = (
        (SOURCE.replace("\n", "\r\n"), (5, 17)),
        (SOURCE.replace("    if", "    // 💡\n    if"), (6, 17)),
        (SOURCE.replace("    if", "    /* 💡 */ if"), None),
        (SOURCE.replace("    if", "    #define STORE values[i]\n    if").replace("values[i] =", "STORE ="), None),
        (SOURCE.replace("i < 64", "i < 64 && i != 1"), None),
        (SOURCE.replace("i < 64", "i > 32"), None),
        (SOURCE.replace("values[i] =", "values[i & 31] ="), None),
        (SOURCE.replace("i < 64", "false"), None),
    )
    for debug in ("-g1", "-g2"):
        for source, location in variants:
            path, output, _ = compile_fixture(compiler, directory, source, "spirv", "spv", "-O3", debug)
            run_command(directory, "spirv-val", "--target-env", "vulkan1.2", output)
            binary = output.read_bytes()
            if location is None:
                rejected(binary, path, source)
            else:
                actual = inspect_write(binary, str(path), source)
                require(actual == Write(64, 32, tuple(range(32, 64)), location), "incorrect source location")


def check_dxil(directory, output, limit, row):
    if row["target"] == "dxil-asm":
        listing = output.read_text(encoding="utf-8")
    else:
        verified = directory / "verified.dxil"
        verified.unlink(missing_ok=True)
        row["validatorNs"] = run_command(directory, "dxv", output, f"-o={verified}")
        require(verified.is_file() and verified.stat().st_size > 0, "dxv produced no verified binary")
        listing = subprocess.check_output(["dxc", "-dumpbin", output], cwd=directory, text=True, timeout=15)
    # These are listing checks only. DXC line numbers can refer to intermediate HLSL.
    require("NumThreads=(64,1,1)" in listing and "@dx.op.flattenedThreadIdInGroup" in listing
            and "[32 x i32] addrspace(3)" in listing and "@dx.op.barrier(" in listing
            and re.search(rf"icmp ult i32 %\d+, {limit}\b", listing), "unexpected DXIL workgroup listing")
    row["locations"] = listing.count("!DILocation")


def check_sources(compiler, directory):
    rows = []
    for limit, opt, debug in product((32, 64), ("-O0", "-O3"), ("-g0", "-g2")):
        source = SOURCE.replace("i < 64", f"i < {limit}")
        for target, suffix in SOURCES.items():
            _, output, row = compile_fixture(compiler, directory, source, target, suffix, opt, debug)
            text = output.read_text(encoding="utf-8")
            require("values" in text and "outputData" in text, f"{target}: missing resources")
            row.update(limit=limit, lineDirectives=text.count("#line "), originalFile="input.slang" in text)
            if target == "glsl":
                checked = directory / "checked.spv"
                checked.unlink(missing_ok=True)
                row["downstreamNs"] = run_command(directory, "glslangValidator", "-V", "--target-env",
                                                    "vulkan1.2", "-S", "comp", "-o", checked, output)
                row["validatorNs"] = run_command(directory, "spirv-val", "--target-env", "vulkan1.2", checked)
                row["product"] = sha256(checked.read_bytes()).hexdigest()
            elif target == "wgsl":
                row["validatorNs"] = run_command(directory, "naga", output)
            elif target == "hlsl":
                checked = directory / "checked.dxil"
                checked.unlink(missing_ok=True)
                row["downstreamNs"] = run_command(directory, "dxc", "-T", "cs_6_6", "-E", "main",
                                                    "-Od", "-Fo", checked, output)
                row["product"] = sha256(checked.read_bytes()).hexdigest()
                check_dxil(directory, checked, limit, row)
            rows.append(row)
        for target in ("dxil", "dxil-asm"):
            _, output, row = compile_fixture(compiler, directory, source, target, target, opt, debug)
            check_dxil(directory, output, limit, row)
            rows.append(dict(row, limit=limit))
    for opt, debug in product(("-O0", "-O3"), ("-g0", "-g2")):
        for target, suffix in LOCAL_OUTPUTS:
            _, output, row = compile_fixture(compiler, directory, LOCAL, target, suffix, opt, debug)
            if target == "cpp":
                row["validatorNs"] = run_command(directory, "clang++", "--no-default-config", "-std=c++17",
                                                  "-fsyntax-only", output)
            elif target == "llvm-shader-ir":
                row["validatorNs"] = run_command(directory, "opt", "-passes=verify", "-disable-output", output)
                row["locations"] = output.read_text(encoding="utf-8").count("!DILocation")
            else:
                checked = directory / "assembled.spv"
                checked.unlink(missing_ok=True)
                row["downstreamNs"] = run_command(directory, "spirv-as", "--target-env", "spv1.5", output, "-o", checked)
                row["validatorNs"] = run_command(directory, "spirv-val", "--target-env", "vulkan1.2", checked)
                row["product"] = sha256(checked.read_bytes()).hexdigest()
            rows.append(row)
    return rows


def cases():
    for limit, opt, debug in product((32, 64), OPTIMIZATIONS, DEBUG):
        yield "spirv", limit, opt, debug
    yield "spirv", 41, "-O3", "-g1"
    for limit, opt, debug in product((32, 64), ("-O0", "-O3"), ("-g0", "-g2")):
        for target in (*SOURCES, "dxil", "dxil-asm"):
            yield target, limit, opt, debug
    for opt, debug in product(("-O0", "-O3"), ("-g0", "-g2")):
        for target, _ in LOCAL_OUTPUTS:
            yield target, None, opt, debug


def validate_matrix(report):
    require(isinstance(report, dict) and report.get("schema") == 1
            and report.get("compiler") == toolchains.SLANG["version"], "missing or stale safety report")
    tools = report.get("tools")
    require(isinstance(tools, dict) and tools.keys() == set(TOOLS)
            and all(isinstance(v, str) and v.strip() for v in tools.values()), "missing tool versions")
    rows = report.get("artifacts")
    require(isinstance(rows, list), "missing artifact evidence")
    required = set(cases())
    for row in rows:
        require(isinstance(row, dict), "invalid artifact record")
        target, limit, opt, debug = key = tuple(row.get(k) for k in ("target", "limit", "optimization", "debug"))
        require(all(type(x) is str for x in (target, opt, debug)) and (limit is None or type(limit) is int)
                and key in required, "unexpected or duplicate safety case")
        required.remove(key)
        source = LOCAL if limit is None else SOURCE.replace("i < 64", f"i < {limit}")
        require(row.get("source") == sha256(source.encode()).hexdigest(), "wrong safety fixture")
        fields = ["compilerNs", "bytes"]
        digests = ["artifact"]
        if target not in ("cuda", "metal", "dxil-asm"):
            fields.append("validatorNs")
        if target in ("glsl", "spirv-asm", "hlsl"):
            digests.append("product")
            fields.append("downstreamNs")
        if target == "spirv":
            fields.append("analysisNs")
            write = asdict(expected(limit, debug))
            require(json.dumps(row.get("write"), sort_keys=True) == json.dumps(write, sort_keys=True),
                    "incorrect workgroup witnesses or source location")
        for field in fields:
            require(type(row.get(field)) is int and row[field] > 0, f"invalid {field}")
        for field in digests:
            require(isinstance(row.get(field), str) and re.fullmatch("[0-9a-f]{64}", row[field]), f"invalid {field}")
    require(not required, "incomplete safety matrix")
    safety_controls.validate(report.get("controls"))


def run(compiler, output):
    coverage.check_registry()
    version = toolchains.version(compiler)
    require(sys.platform == "linux" and version == toolchains.SLANG["version"], "requires pinned Linux slangc")
    with tempfile.TemporaryDirectory() as temp:
        directory = Path(temp).resolve()
        matrix = [check_spirv(compiler, directory, *case)
                  for case in product((32, 64), OPTIMIZATIONS, DEBUG)]
        # A partially unsafe guard catches implementations that simply classify a
        # module as safe or unsafe by array and group size.
        partial = check_spirv(compiler, directory, 41, "-O3", "-g1")
        location_controls(compiler, directory)
        products = check_sources(compiler, directory)
        controls = safety_controls.collect(compiler, directory)
    import resource
    report = {"schema": 1, "compiler": version, "platform": platform.platform(),
              "maxChildRssKiB": resource.getrusage(resource.RUSAGE_CHILDREN).ru_maxrss,
              "tools": {tool: subprocess.check_output([tool, "--version"], text=True, timeout=10).strip()[:256]
                        for tool in TOOLS},
              "artifacts": [*matrix, partial, *products], "controls": controls}
    validate_matrix(report)
    output.mkdir(parents=True, exist_ok=True)
    (output / "report.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(f"{len(matrix)} workgroup cases, partial guard, rejection controls and {len(products)} other products passed")


if __name__ == "__main__":
    run(Path(sys.argv[1]).resolve(strict=True), Path(sys.argv[2]))
