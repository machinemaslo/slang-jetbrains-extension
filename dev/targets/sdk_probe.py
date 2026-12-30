"""Linux only: compare target-indexed SDK sessions with single-target CLI and artifacts."""

import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import statistics
import subprocess
import tempfile
import time

from ..test_target_reflection import COMPILER, FILL, run, spirv_layout
from .cpu import layout
from .replay import WGSL_WORDS


TARGETS = {"s": ("spirv", "spirv_1_5"), "h": ("hlsl", "sm_6_0")}
OFFSET_LAYOUT = (96, (0, 64, 80))


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def revisions(root):
    original = FILL.read_text()
    edited = original.replace("float4 tint;", "float2 tint;").replace("material.color;", "material.color.xy;")
    offset = original.replace("float4 tint;", "[[vk::offset(64)]] float4 tint;")
    require(len({original, edited, offset}) == 3, "fill fixture changed")
    paths = []
    for name, text in (("original", original), ("edited", edited), ("offset", offset)):
        path = root / f"{name}.slang"
        path.write_text(text)
        paths.append(path)
    return paths


def cli_command(compiler, source, key, path, report):
    name, profile = TARGETS[key]
    return (compiler, source, "-entry", "main", "-stage", "compute", "-target", name, "-profile", profile,
            "-matrix-layout-column-major", "-o", path, "-reflection-json", report)


def cli_baseline(compiler, root, sources):
    reflected, times = {}, []
    for source in sources:
        elapsed = 0
        for key, (name, _) in TARGETS.items():
            report = root / f"{source.stem}.{name}.json"
            path = report.with_suffix("")
            start = time.perf_counter_ns()
            run(*cli_command(compiler, source, key, path, report))
            elapsed += time.perf_counter_ns() - start
            reflected[source.stem, name] = layout(report)
        times.append(elapsed / 1e6)
    return reflected, times


def check_artifact(path, name, source, reflected, dxc):
    if name == "spirv":
        run("spirv-val", "--target-env", "vulkan1.2", path)
        actual = spirv_layout(path, "Tile")
        if source == "offset":
            require(reflected == (48, (0, 16, 32)), f"revisit explicit offset behavior: {reflected}")
            require(actual == OFFSET_LAYOUT, f"wrong decorated offset: {actual}")
            return
    elif dxc:
        listing = path.with_suffix(".asm")
        run(dxc, "-T", "cs_6_0", "-E", "main", path, "-Fo", path.with_suffix(".dxil"), "-Fc", listing)
        text = listing.read_text()
        size, = re.findall(r"\$Element;.*?Size:\s*(\d+)", text)
        fields = re.findall(r"\b(scale|tint|weight)_0;.*?Offset:\s*(\d+)", text)
        require([k for k, _ in fields] == ["scale", "tint", "weight"], f"unexpected DXC fields: {fields}")
        actual = int(size), tuple(int(n) for _, n in fields)
    else:
        return
    require(actual == reflected, f"{name}/{source}: artifact {actual} differs from reflection {reflected}")


def parse_sample(lines, order, index):
    layouts, backend_us = {}, {}
    for slot, key in enumerate(order):
        name = TARGETS[key][0]
        row = next(lines).split()
        require(len(row) == 12 and row[:4] == ["layout", str(index), str(slot), name]
                and row[5:11:2] == ["scale", "tint", "weight"], f"invalid layout sample: {row}")
        layouts[name] = int(row[4]), tuple(map(int, row[6:11:2]))
        backend_us[name] = int(row[11])
    kind, number, front, peak, rss = next(lines).split()
    require(kind == "sample" and int(number) == index, "missing session sample")
    return layouts, {"frontendUs": int(front), "targetUs": backend_us,
                     "peakKiB": int(peak), "residentKiB": int(rss)}


def measure(exe, root, order, count, sources, expected, digests, dxc, version):
    directory = root / order
    directory.mkdir()
    start = time.perf_counter_ns()
    result = subprocess.run([exe, order, str(count), *sources], cwd=directory, text=True,
                            capture_output=True, timeout=60)
    wall_ms = (time.perf_counter_ns() - start) / 1e6
    require(result.returncode == 0, f"{order}: {result.stderr}")
    lines = iter(result.stdout.splitlines())
    kind, build, global_us = next(lines).split()
    require(kind == "global" and build == version, f"SDK {build}, CLI {version}")
    samples = []
    for index in range(count):
        source = sources[index % len(sources)].stem
        layouts, sample = parse_sample(lines, order, index)
        for name, actual in layouts.items():
            require(actual == expected[source, name], f"{order}/{index}/{name}: {actual} vs {expected[source, name]}")
            path = directory / f"{index}.{name}"
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            identity = source, name
            if identity not in digests:
                check_artifact(path, name, source, actual, dxc)
                digests[identity] = digest
            require(digests[identity] == digest, f"artifact changed with session or target order: {identity}")
        samples.append({"source": source, **sample})
    require(next(lines, None) is None, "extra samples")
    warm = [(s["frontendUs"] + sum(s["targetUs"].values())) / 1000 for s in samples[1:]]
    return {"startupMs": int(global_us) / 1000, "wallMs": wall_ms, "warmMedianMs": statistics.median(warm),
            "peakKiB": samples[-1]["peakKiB"], "samples": samples}


def build_probe(compiler, exe, *, sequence=False):
    tools = compiler.parent
    flags = []
    if sequence:
        source = Path(__file__).with_name("wgsl") / "sequence.slang"
        flags.append("-DTRUSTED_SEQUENCE=" + json.dumps(source.read_text()))
    run("clang++", "-std=c++17", "-O2", "-Wall", "-Wextra", "-Werror", "-isystem", tools.parent.parent / "include",
        *flags, Path(__file__).with_name("sdk") / "probe.cpp", "-L", tools, f"-Wl,-rpath,{tools}",
        "-lslang-compiler", "-o", exe)


def callable_sequence(compiler):
    """Trusted local fixture only. The regular worker is compiled without this entry."""
    with tempfile.TemporaryDirectory() as temp:
        exe = Path(temp) / "callable"
        build_probe(compiler, exe, sequence=True)
        result = subprocess.run(["prlimit", "--core=0", "--", exe], cwd=temp, timeout=30,
                                text=True, capture_output=True)
        require(result.returncode == 0, f"host-callable {result.returncode}: {result.stderr}")
        require(result.stdout.split() == ["sequence", *map(str, WGSL_WORDS)], "LLVM callable readback mismatch")
        return list(WGSL_WORDS)


def probe(compiler, count, dxc):
    version = subprocess.check_output([compiler, "-version"], stderr=subprocess.STDOUT, text=True).strip()
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        exe = root / "sdk-probe"
        build_probe(compiler, exe)
        sources = revisions(root)
        expected, times = cli_baseline(compiler, root, sources)
        digests = {}
        sessions = {order: measure(exe, root, order, count, sources, expected, digests, dxc, version)
                    for order in ("s", "h", "sh", "hs")}
        return {"version": version, "dxc": dxc, "cliPairMs": times, "sessions": sessions,
                "artifacts": {f"{s}.{t}": digest for (s, t), digest in digests.items()},
                "layouts": {f"{s}.{t}": value for (s, t), value in expected.items()},
                "explicitSpirvArtifact": OFFSET_LAYOUT}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--slangc", type=Path, default=Path(COMPILER))
    parser.add_argument("--count", type=int, default=12)
    parser.add_argument("--require-dxc", action="store_true")
    parser.add_argument("--callable", action="store_true", help="JIT and dispatch the trusted sequence fixture via LLVM")
    args = parser.parse_args()
    dxc = shutil.which("dxc")
    if args.require_dxc and not dxc:
        parser.error("DXC is required")
    if not 4 <= args.count <= 100:
        parser.error("use 4 to 100 sessions per order")
    compiler = args.slangc.absolute()
    report = probe(compiler, args.count, dxc)
    if args.callable:
        report["llvmHostCallable"] = callable_sequence(compiler)
    print(json.dumps(report, indent=2))
