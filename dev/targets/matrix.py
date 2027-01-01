"""Generate an offline per-target evidence matrix from one verified native run."""

import argparse
from pathlib import Path
import re

from . import replay, run
from .kotlin_replay import bundles


PLATFORMS = ("linux", "win32", "darwin")


def observed(manifest, target, wgsl_cpu=False):
    """Name only the independently checked fixture and keep execution separate."""
    probes = manifest["probes"]
    common = probes["common"]
    native = probes.get("windows", {})
    metal = probes.get("macos", {})
    backends = common.get("backendProbes", {})
    checks, execution = [], []

    def add(labels, label, phase):
        status = phase.get("status")
        if status == "passed":
            labels.append(label)
        elif status in ("failed", "missing", "unavailable"):
            labels.append(f"{label} ({status})")

    record = common["targets"][target]
    if target in run.OUTPUTS and record.get("artifact", {}).get("status") == "passed":
        validator, _ = run.validator_recipe(target, record["artifact"]["output"], common.get("recipeVersion", 1))
        if target in run.ASSEMBLY:
            validator = "spirv-as + spirv-val"
        if target == "slangvm":
            validator = "VM framing"
        if target in run.listings.DUMPS:
            validator = "metal-objdump" if target == "metallib" else f"{run.listings.DUMPS[target][0]} dumpbin"
        elif target.removesuffix("-asm") in run.listings.DUMPS:
            validator = "match native disassembly"
        if validator:
            add(checks, validator, record["validation"])
    stages = common.get("stages", {}).get(target, {})
    fixtures = stages.get("fixtures", {})
    if stages.get("status") == "passed" and all(
        fixtures.get(name, {}).get("status") == "passed" for name in replay.STAGES
    ):
        stripped = all(fixtures[name].get("stripped", {}).get("status") == "passed" for name in replay.STAGES)
        checks.append("stage interfaces" + (" (original + stripped)" if stripped else ""))
    if target in ("dxil", "dxbc"):
        add(checks, "disassembly", native.get(f"{target}_dump", {}))
        api = "d3d11" if target == "dxbc" else "d3d12"
        add(execution, f"{api} WARP", native.get(f"{api}_dispatch", {}))
    if target == "metal":
        add(checks, "Apple MSL → library", metal.get("compile", {}))
        if metal.get("compile", {}).get("status") == "passed":
            dispatch = metal.get("commands", {}).get("dispatch", {})
            device = " (paravirtual)" if "Device: Apple Paravirtual device" in dispatch.get("stdout", "") else ""
            add(execution, "Apple-linked library" + device, metal.get("runtime", {}))
    if target == "metallib":
        add(execution, "Slang library", metal.get("library-runtime", {}))
    if target == "wgsl":
        wgsl = backends.get("wgsl", {})
        add(checks, "wgpu (sequence)", wgsl.get("validation", {}))
        add(execution, "wgpu (sequence, CPU)" if wgsl_cpu else "wgpu (sequence)", wgsl.get("runtime", {}))
    if target == "cpp":
        cpu = backends.get("cpu", {})
        add(checks, "ABI", cpu.get("abi", {}))
        add(execution, "host dispatch", cpu.get("runtime", {}))
    if target == "llvm-shader-ir":
        add(checks, "LLVM verification with negative control", backends.get("cpu", {}).get("llvm", {}))
    if target in ("cuda", "cuh"):
        add(checks, "NVRTC + stride controls", backends.get("cuda", {}).get("checks", {}).get("nvrtc", {}))
    if target in ("cuda", "ptx"):
        cuda = backends.get("cuda", {})
        inputs = cuda.get("checks", {})
        if target == "cuda" and inputs.get("cuda", {}).get("input") == "common/fill.cu":
            add(checks, "NVCC", inputs["cuda"])
        ptx = "common/fill.ptx" if target == "ptx" else "cuda/nvcc.ptx"
        if inputs.get("ptx", {}).get("input") == ptx:
            add(checks, "ptxas" if target == "ptx" else "ptxas (NVCC output)", inputs["ptx"])
        runtime = cuda.get("runtime", {})
        if runtime.get("input") == ptx:
            if runtime.get("status") == "unavailable" and "SLANG_CUDA_RUN=1" in runtime.get("reason", ""):
                execution.append("CUDA readback (disabled)")
            else:
                add(execution, "CUDA driver (reported only)" if runtime.get("status") == "passed"
                    else "CUDA driver", runtime)
    return checks, execution


def matrix(root):
    reports = {}
    revisions = set()
    wgsl_cpu = False
    for directory in bundles(root):
        manifest = run.verify(directory)
        platform = manifest["platform"]
        if platform in reports:
            raise ValueError(f"duplicate platform: {platform}")
        common = manifest["probes"]["common"]
        if platform == "linux" and any(item["path"] == "wgsl/wgpu.log" for item in manifest["artifacts"]):
            wgsl_cpu = b"'adapter_type': 'CPU'" in replay.read_fixture(directory, "wgsl/wgpu.log")
        sha = common.get("githubSha", "")
        if not isinstance(sha, str) or not re.fullmatch("[0-9a-f]{40}", sha):
            raise ValueError("missing native commit")
        revisions.add((sha, manifest["compilerVersion"], tuple(sorted(common["targets"]))))
        reports[platform] = manifest
    if set(reports) != set(PLATFORMS) or len(revisions) != 1:
        raise ValueError("expected Linux, Windows and macOS with the same commit, compiler version and target list")
    (sha, version, targets), = revisions
    lines = [f"Slang {version} · `{sha}` · {len(targets)} targets", "",
             "Platform cells show frontend / generation for `fill.comp.slang`. A dash means no result recorded.",
             "Checks and execution passed unless marked otherwise. Separate probes may regenerate the shader.",
             "Stage interfaces cover vertex and matching/mismatched fragment fixtures. wgpu uses `sequence.slang`.",
             "Metal readbacks identify the library tested. Device details are in the bundle logs.", "",
             "| Target | Linux | Windows | macOS | Independent checks | Execution |",
             "|---|---|---|---|---|---|"]
    for target in targets:
        cells, checks, execution = [], [], []
        for platform in PLATFORMS:
            manifest = reports[platform]
            phases = manifest["probes"]["common"]["targets"][target]
            cells.append(" / ".join(phases.get(key, {}).get("status", "—") for key in ("noCodegen", "artifact")))
            tested, ran = observed(manifest, target, platform == "linux" and wgsl_cpu)
            for labels, results in ((tested, checks), (ran, execution)):
                if labels:
                    results.append(f"{platform}: {', '.join(labels)}")
        cells.extend(["; ".join(values) or "—" for values in (checks, execution)])
        lines.append(f"| `{target}` | " + " | ".join(cells) + " |")
    return "\n".join(lines)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundles", type=Path)
    print(matrix(parser.parse_args().bundles))
