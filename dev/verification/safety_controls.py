"""Paired Slang frontend controls. A successful compile says nothing about runtime safety."""

from hashlib import sha256
import re
import subprocess
import time

from . import coverage


LLVM = {"host-object-code", "llvm-host-ir", "llvm-shader-ir"}
NO_SYNC = LLVM | {"cpp", "exe", "host-callable", "host-host-callable", "hpp", "object-code",
                  "shader-sharedlib", "sharedlib", "torch"}


def compute(body, declarations="", size=64):
    return f"""RWStructuredBuffer<uint> outputData;
{declarations}
[shader("compute")] [numthreads({size},1,1)]
void main(uint i : SV_GroupIndex) {{
    {body}
}}
"""


def controls():
    scalar = "outputData[i] = i / 1;"
    yield "division", compute(scalar), compute(scalar.replace("/ 1", "/ 0"))
    yield "shift", compute("outputData[i] = i << 31;"), compute("outputData[i] = i << 32;")
    yield "dimensions", compute(scalar), compute(scalar, size=0)
    local = "uint a[4] = {1,2,3,4}; outputData[i] = a[i & 3];"
    yield "bounds", compute(local), compute(local.replace("i & 3", "i"))
    barrier = "GroupMemoryBarrierWithGroupSync(); outputData[i] = i;"
    yield "barrier", compute(barrier), compute("if (i < 32) " + barrier)
    fragment = """[shader("fragment")]
float4 main(float4 p : SV_Position) : SV_Target {
    float v = ddx(p.x);
    return float4(v);
}
"""
    yield "derivative", fragment, fragment.replace("float v = ddx", "float v = 0; if (p.y > 1) v = ddx")
    shared = "groupshared uint a[64];"
    store = "a[i] = i; GroupMemoryBarrierWithGroupSync(); outputData[i] = a[(i+1) & 63];"
    yield "sharedBytes", compute(store, shared), compute(store, shared.replace("[64]", "[65536]"))
    yield "conflict", compute(store, shared), compute(store.replace("a[i]", "a[0]").replace("a[(i+1) & 63]", "a[0]"), shared)
    yield "ordering", compute(store, shared), compute(store.replace("GroupMemoryBarrierWithGroupSync();", ""), shared)


def observe(compiler, directory, target, source):
    source_file = directory / "control.slang"
    source_file.write_bytes(source.encode())
    output = directory / ("control.cubin" if target == "cuobj" else "control.unused")
    start = time.perf_counter_ns()
    result = subprocess.run([compiler, source_file.name, "-entry", "main", "-target", target,
                             "-no-codegen", "-o", output.name], cwd=directory, capture_output=True,
                            text=True, timeout=15)
    elapsed = time.perf_counter_ns() - start
    codes = re.findall(r"^(?:error|warning)\[(E\d+)]", result.stderr, re.M)
    if (result.stdout or output.exists() or result.returncode not in (0, 255)
            or (result.stderr and not codes) or (result.returncode == 255) != ("error[" in result.stderr)
            or any(code.startswith("E99") for code in codes)):
        raise ValueError(f"{target}: unexpected compiler result {result.returncode}: {result.stderr[:512]}")
    return {"source": sha256(source.encode()).hexdigest(), "ns": elapsed, "codes": codes,
            "exit": result.returncode}


def expected_codes(target, check):
    """Pinned compiler observations for these inputs, independent of generation support."""
    if target == "c":
        return ["E36107"], ["E31102", "E36107"] if check == "dimensions" else ["E36107"]
    if check == "derivative" and target in LLVM:
        return ["E36107"], ["E36107"]
    if target in NO_SYNC and check in ("barrier", "sharedBytes", "conflict", "ordering"):
        return ["E36107"], [] if check == "ordering" else ["E36107"]
    return [], {"division": ["E30002"], "shift": ["E41030"], "dimensions": ["E31102"]}.get(check, [])


def validate(rows):
    if not isinstance(rows, dict) or rows.keys() != set(coverage.TARGETS):
        raise ValueError("missing safety target")
    for target, checks in rows.items():
        if not isinstance(checks, dict) or checks.keys() != {name for name, _, _ in controls()}:
            raise ValueError(f"{target}: incomplete safety controls")
        for name, control, changed in controls():
            pair = checks[name]
            if not isinstance(pair, list) or len(pair) != 2:
                raise ValueError(f"{target}: missing {name} pair")
            for sample, source, codes in zip(pair, (control, changed), expected_codes(target, name)):
                expected_exit = 255 if codes and codes != ["E41030"] else 0
                if (not isinstance(sample, dict) or sample.get("codes") != codes
                        or sample.get("source") != sha256(source.encode()).hexdigest()
                        or type(sample.get("ns")) is not int or sample["ns"] <= 0
                        or type(sample.get("exit")) is not int or sample["exit"] != expected_exit):
                    raise ValueError(f"{target}: unexpected {name} control: {sample}")


def decisions(rows):
    """Describe only what the paired fixtures establish, including applicability failures."""
    validate(rows)
    for target, checks in rows.items():
        decisions_for_target = {}
        for name, (control, changed) in checks.items():
            if control["codes"]:
                verdict = "unsupported"
            elif changed["codes"]:
                verdict = "compiler " + ", ".join(changed["codes"])
            elif target == "spirv" and name == "bounds":
                verdict = "fixed workgroup fixture only"
            else:
                verdict = "unresolved"
            decisions_for_target[name] = verdict
        yield target, decisions_for_target


def collect(compiler, directory):
    rows = {}
    for target in coverage.TARGETS:
        samples = {}
        rows[target] = {}
        for check, control, changed in controls():
            for source in (control, changed):
                if source not in samples:
                    samples[source] = observe(compiler, directory, target, source)
            rows[target][check] = [samples[control], samples[changed]]
        print(target, {key: [item["codes"] for item in pair] for key, pair in rows[target].items()}, flush=True)
    return rows
