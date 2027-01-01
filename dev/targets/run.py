"""Collect target evidence in an empty directory, or check a copied bundle offline."""

import argparse
import importlib
import os
from pathlib import Path
import platform
import re
import shutil
import sys

if __package__:
    from . import cuda, evidence, listings, specialized, stages
    from .commands import PROFILES, invoke
    from .vm import kernel_size
else:
    import cuda
    import evidence
    import listings
    import specialized
    import stages
    from commands import PROFILES, invoke
    from vm import kernel_size


# File-producing shader targets for the compute fixture. Host programs and
# callable targets require different inputs and a different success criterion.
BASE_OUTPUTS = {
    "spirv": "spv", "glsl": "glsl", "hlsl": "hlsl", "dxil": "dxil", "dxbc": "dxbc",
    "metal": "metal", "metallib": "metallib", "wgsl": "wgsl", "wgsl-spirv": "wgsl.spv",
    "cpp": "cpp", "cuda": "cu", "ptx": "ptx", "cuobj": "cubin", "llvm-shader-ir": "ll",
    "object-code": "o",
}
OUTPUTS = {**BASE_OUTPUTS, **{target: target for target in (
    "c", "hpp", "cuh", "slangvm", "spirv-asm", "dxil-asm", "dxbc-asm", "metallib-asm", "wgsl-spirv-asm",
)}}
ASSEMBLY = ("spirv-asm", "wgsl-spirv-asm")
VALIDATED_OUTPUTS = {"glsl": "glsl.spv", "hlsl": "hlsl.dxil",
                     **{name: f"{name}.spv" for name in ASSEMBLY}}


def check_reflection(path):
    data = evidence.load(path)
    if not isinstance(data, dict) or not isinstance(data.get("parameters"), list):
        raise ValueError("missing parameters")
    entries = data.get("entryPoints")
    if not isinstance(entries, list) or len(entries) != 1 or not isinstance(entries[0], dict):
        raise ValueError("expected one entry")
    if entries[0].get("name") != "main" or entries[0].get("stage") != "compute":
        raise ValueError("wrong entry or stage")


def check_output(path):
    if not path.is_file() or not path.stat().st_size:
        raise ValueError("missing or empty output")
    with path.open("rb") as stream:
        header = stream.read(32)
    if path.suffix == ".spv" and (len(header) < 20 or path.stat().st_size % 4 or header[:4] != b"\x03\x02#\x07"):
        raise ValueError("bad SPIR-V header or length")
    if path.suffix in (".dxbc", ".dxil") and header[:4] != b"DXBC":
        raise ValueError("missing DirectX container")
    if path.suffix == ".slangvm":
        kernel_size(header, path.stat().st_size)


def recipe(slangc, target, frontend, *, version=2):
    args = [slangc, evidence.SOURCE.name, "-entry", "main", "-stage", "compute", "-target", target]
    profile = PROFILES.get(target if version == 1 else target.removesuffix("-asm"))
    if profile:
        args.extend(["-profile", profile])
    if frontend:
        key = f"{target}.frontend"
        output = f"{key}.json"
        args.extend(["-no-codegen", "-reflection-json", output, "-o", f"{key}.unused"])
    else:
        key = f"{target}.artifact"
        output = f"fill.{OUTPUTS[target]}"
        args.extend(["-o", output, "-reflection-json", f"{key}.json"])
    return key, output, list(map(str, args))


def compile_target(directory, slangc, target, frontend):
    key, output, args = recipe(slangc, target, frontend)
    result, text = invoke(directory, key, *args)
    if result["status"] == "passed":
        try:
            if frontend:
                check_reflection(directory / output)
            else:
                check_output(directory / output)
            result["output"] = output
        except (OSError, ValueError) as error:
            result.update(status="failed", reason=str(error))
    elif "failed to load downstream compiler" in text or "pass-through compiler not found" in text:
        result.update(status="missing", reason="downstream compiler unavailable")
    return result


def validator_recipe(target, filename, version=3):
    if version >= 3:
        if target in ASSEMBLY:
            return "spirv-as", ["--target-env", "vulkan1.2", filename, "-o", VALIDATED_OUTPUTS[target]]
        if target == "hpp":
            return "clang++", ["-std=c++17", "-x", "c++-header", "-fsyntax-only", filename]
        if target == "c":
            return "clang", ["-std=c11", "-fsyntax-only", filename]
    if target in ("spirv", "wgsl-spirv"):
        return "spirv-val", ["--target-env", "vulkan1.2", filename]
    if target == "glsl":
        return "glslangValidator", ["-V", "-S", "comp", filename, "-o", VALIDATED_OUTPUTS[target]]
    if target == "hlsl":
        return "dxc", ["-E", "main", "-T", "cs_6_0", "-Fo", VALIDATED_OUTPUTS[target], filename]
    if target == "llvm-shader-ir":
        return "opt", ["-passes=verify", "-disable-output", filename]
    if target == "cpp":
        return "clang++", ["-std=c++17", "-fsyntax-only", filename]
    return None, []


def validate_vm(directory):
    try:
        specialized.check_vm((directory / "fill.slangvm").read_bytes())
    except (OSError, ValueError) as error:
        return {"status": "failed", "reason": str(error)}
    return {"status": "passed", "detail": "VM kernel RIFF, IR and AST envelopes"}


def validate(directory, tools, target, artifact, targets=None):
    if artifact["status"] != "passed":
        return {"status": "skipped", "reason": "no artifact"}
    if target == "slangvm":
        return validate_vm(directory)
    base = target.removesuffix("-asm")
    if base in listings.DUMPS:
        if target == base:
            return listings.dump(directory, target)
        binary = (targets or {}).get(base, {}).get("validation", {"status": "skipped"})
        return listings.compare(directory, base, binary)
    result = run_validator(directory, tools, target, artifact, target)
    if target in ASSEMBLY and result["status"] == "passed":
        check = run_validator(directory, tools, base, result, target + ".assembled")
        return {"status": check["status"], "assembly": result, "verification": check}
    return result


def run_validator(directory, tools, target, artifact, key):
    name, args = validator_recipe(target, artifact["output"])
    if not name:
        return {"status": "skipped", "reason": "no common validator"}
    if name not in tools:
        tool = shutil.which(name)
        if not tool:
            tools[name] = {"status": "missing"}
        else:
            path = Path(tool).absolute()
            info, version = invoke(directory, name, path, "--version")
            info.update(version=version, sha256=evidence.sha256(path))
            if not version:
                info.update(status="failed", reason="empty tool version")
            tools[name] = info
    info = tools[name]
    if info["status"] != "passed":
        return {"status": info["status"], "reason": f"{name} version unavailable"}
    result, _ = invoke(directory, f"{key}.validation", info["command"][0], *args)
    if target in VALIDATED_OUTPUTS and result["status"] == "passed":
        try:
            check_output(directory / VALIDATED_OUTPUTS[target])
            result["output"] = VALIDATED_OUTPUTS[target]
        except (OSError, ValueError) as error:
            result.update(status="failed", reason=str(error))
    return result


def target_names(text):
    names = set(re.findall(r"^  ([a-z][a-z0-9-]*)(?=[:,\s]|$)", text, re.M)) - {"none", "unknown"}
    if "spirv" not in names:
        raise ValueError("could not enumerate slangc targets")
    return sorted(names)


def common_probe(slangc, directory):
    directory.mkdir()
    shutil.copyfile(evidence.SOURCE, directory / evidence.SOURCE.name)
    compiler, version = invoke(directory, "version", slangc, "-version")
    if compiler["status"] != "passed" or not version:
        raise ValueError(f"slangc version unavailable: {compiler}")
    compiler.update(version=version, sha256=evidence.sha256(slangc))
    help_result, text = invoke(directory, "targets", slangc, "-h", "target")
    if help_result["status"] != "passed":
        raise ValueError("could not enumerate slangc targets")
    tools, targets = {}, {}
    for target in target_names(text):
        record = targets[target] = {"noCodegen": compile_target(directory, slangc, target, True)}
        if target in OUTPUTS:
            artifact = record["artifact"] = compile_target(directory, slangc, target, False)
            record["validation"] = validate(directory, tools, target, artifact, targets)
    return {"platform": sys.platform, "machine": platform.machine(), "cwd": str(directory), "recipeVersion": 3,
            "compiler": compiler, "help": help_result, "tools": tools, "targets": targets}


def check_command(directory, result, key, command):
    if (result["command"] != command or result["log"] != key + ".log"
            or not (directory / (key + ".log")).is_file()):
        raise ValueError(f"wrong {key} recipe or log")
    if result["status"] == "passed":
        if type(result["exitCode"]) is not int or result["exitCode"] != 0:
            raise ValueError(f"invalid {key} exit")
    elif result["status"] not in ("failed", "missing"):
        raise ValueError(f"invalid {key} status")


def check_validation(directory, target, record, common, version):
    artifact, result = record["artifact"], record["validation"]
    tools = common["tools"]
    base = target.removesuffix("-asm")
    if version >= 3 and artifact["status"] == "passed":
        if target == "slangvm":
            if result != validate_vm(directory):
                raise ValueError("inconsistent Slang VM framing check")
            return
        if base in listings.DUMPS:
            if target != base:
                binary = common["targets"].get(base, {}).get("validation", {"status": "skipped"})
                if result != listings.compare(directory, base, binary):
                    raise ValueError(f"inconsistent {target} comparison")
            elif result["status"] != "missing":
                path = result["command"][0]
                check_command(directory, result, f"{target}.validation",
                              [path, *listings.DUMPS[target][1:], artifact["output"]])
                if not re.fullmatch("[0-9a-f]{64}", result["sha256"]):
                    raise ValueError("invalid dump tool identity")
                if result["status"] == "passed":
                    listings.inspect(directory, target)
            return
        if target in ASSEMBLY and ("assembly" in result or result["status"] == "passed"):
            assembled = result["assembly"]
            if assembled["status"] != "passed" or result["verification"]["status"] != result["status"]:
                raise ValueError(f"inconsistent {target} verification")
            check_validator(directory, target, artifact, assembled, tools, target, version)
            check_validator(directory, base, assembled, result["verification"], tools, target + ".assembled", version)
            return
    check_validator(directory, target, artifact, result, tools, target, version)


def check_validator(directory, target, artifact, result, tools, key, version):
    name, args = validator_recipe(target, artifact.get("output"), version)
    if not name or artifact["status"] != "passed":
        if result["status"] != "skipped":
            raise ValueError(f"unexpected validation: {target}")
        return
    tool = tools[name]
    if tool["status"] != "passed":
        if tool["status"] not in ("missing", "failed") or result["status"] != tool["status"]:
            raise ValueError(f"validator unavailable: {target}")
        return
    path = tool["command"][0]
    check_command(directory, tool, name, [path, "--version"])
    version = (directory / f"{name}.log").read_text(encoding="utf-8", errors="replace").strip()
    if not version or version != tool["version"] or not re.fullmatch("[0-9a-f]{64}", tool["sha256"]):
        raise ValueError(f"invalid {name} identity")
    check_command(directory, result, f"{key}.validation", [path, *args])
    if target in VALIDATED_OUTPUTS and result["status"] == "passed":
        if result["output"] != VALIDATED_OUTPUTS[target]:
            raise ValueError(f"wrong {target} validator output")
        check_output(directory / result["output"])


def check_native_outputs(output, probes):
    common = probes["common"]
    backend = common.get("backendProbes", {}).get("cuda", {})
    if backend.get("checks", {}).get("nvrtc", {}).get("status") == "passed":
        directory = output / "cuda"
        result = backend["commands"]["nvrtc"]
        python, _, _, helper = result["command"]
        check_command(directory, result, "nvrtc", [python, "-I", "-B", helper])
        if result["status"] != "passed" or not helper.endswith("/cuda/compile.py"):
            raise ValueError("invalid NVRTC command")
        for suffix in ("cu", "cuh"):
            cuda.read_artifact(output / "common" / f"fill.{suffix}")
        cuda.check_compilation(directory, (directory / "nvrtc.log").read_text(encoding="utf-8", errors="replace"))
    metal = probes.get("macos", {})
    if metal.get("library-runtime", {}).get("status") == "passed":
        dispatch = metal["commands"]["dispatch-library"]
        if (dispatch["exit"] != 0 or "Readback matched" not in dispatch["stdout"].splitlines()
                or dispatch["argv"] != [metal["commands"]["dispatch"]["argv"][0], common["cwd"] + "/fill.metallib"]):
            raise ValueError("inconsistent Slang metallib readback")


def verify(output):
    manifest = evidence.verify(output)
    common = manifest["probes"]["common"]
    directory = output / "common"
    advertised = target_names((directory / "targets.log").read_text(encoding="utf-8", errors="replace"))
    try:
        targets = common["targets"]
        version = common.get("recipeVersion", 1)
        if type(version) is not int or version not in (1, 2, 3):
            raise ValueError("unknown target recipe version")
        outputs = BASE_OUTPUTS if version == 1 else OUTPUTS
        compiler = common["compiler"]["command"][0]
        check_command(directory, common["compiler"], "version", [compiler, "-version"])
        check_command(directory, common["help"], "targets", [compiler, "-h", "target"])
        if (common["compiler"]["status"] != "passed" or common["help"]["status"] != "passed"
                or not re.fullmatch("[0-9a-f]{64}", common["compiler"]["sha256"])):
            raise ValueError("invalid compiler identity")
        if not isinstance(targets, dict) or sorted(targets) != advertised:
            raise ValueError("incomplete target coverage")
        for target, record in targets.items():
            phases = {"noCodegen", "artifact", "validation"} if target in outputs else {"noCodegen"}
            if not isinstance(record, dict) or set(record) != phases:
                raise ValueError(f"incomplete phases for {target}")
            for phase in phases - {"validation"}:
                result = record[phase]
                frontend = phase == "noCodegen"
                key, filename, args = recipe(compiler, target, frontend, version=version)
                check_command(directory, result, key, args)
                if result["status"] == "passed":
                    if result["output"] != filename:
                        raise ValueError(f"wrong {target} {phase} output")
                    (check_reflection if frontend else check_output)(directory / filename)
            if "validation" in phases:
                check_validation(directory, target, record, common, version)
        if version == 3:
            check_native_outputs(output, manifest["probes"])
    except (KeyError, IndexError, TypeError, AttributeError) as error:
        raise ValueError("malformed common probe") from error
    return manifest


def collect_probe(name, slangc, output, **options):
    module = importlib.import_module(f".{name}", __package__) if __package__ else importlib.import_module(name)
    return module.probe(slangc, output, evidence.SOURCE, **options)


def collect(slangc, output, *, extended=False):
    if extended and sys.platform != "linux":
        raise ValueError("--extended requires Linux")
    slangc = slangc.absolute()
    output.mkdir(parents=True, exist_ok=True)
    if output.is_symlink() or any(output.iterdir()):
        raise ValueError("output must be an empty directory")
    output = output.resolve()
    source_hash = evidence.sha256(evidence.SOURCE)
    common = common_probe(slangc, output / "common")
    common["stages"] = stages.collect(slangc, output)
    if extended:
        common["backendProbes"] = {
            name: collect_probe(name, slangc, output) for name in evidence.replay.LINUX_PROBES
        }
    revision = os.environ.get("GITHUB_SHA", "")
    if re.fullmatch("[0-9a-f]{40}", revision):
        common["githubSha"] = revision
    probes = {"common": common}
    native = evidence.NATIVE.get(sys.platform)
    if native:
        options = {}
        if native == "macos" and all(common["targets"].get(name, {}).get("validation", {}).get("status") == "passed"
                                     for name in ("metallib", "metallib-asm")):
            options["common"] = output / "common"
        probes[native] = collect_probe(native, slangc, output, **options)
    for name, result in probes.items():
        path = output / f"{name}.json"
        if not path.exists():
            evidence.save(path, result)
    manifest = {"schemaVersion": 1, "platform": sys.platform, "compilerVersion": common["compiler"]["version"],
                "sourceSha256": source_hash, "probes": probes, "artifacts": evidence.inventory(output)}
    evidence.save(output / "manifest.json", manifest)
    return verify(output)


def require_cuda(common):
    checks = common.get("backendProbes", {}).get("cuda", {}).get("checks", {})
    for name, tool, source in (("cuda", "NVCC", "common/fill.cu"), ("nvrtc", "NVRTC", None),
                               ("ptx", "ptxas", "common/fill.ptx")):
        check = checks.get(name, {})
        if check.get("status") != "passed" or (source and check.get("input") != source):
            raise ValueError(f"{tool} must accept {source or 'fill.cu and fill.cuh'} and reject negative controls")
    for name in ("cuda", "cuh", "ptx"):
        if common["targets"].get(name, {}).get("artifact", {}).get("status") != "passed":
            raise ValueError(f"missing required Slang {name} artifact")


def check_required(manifest, *, extended=False):
    probes = manifest["probes"]
    targets = probes["common"]["targets"]
    required = {name: targets.get(name, {}).get("artifact", {}) for name in ("spirv", "glsl", "hlsl", "metal", "wgsl")}
    if probes["common"].get("recipeVersion") == 3:
        native = {"linux": ("hpp",), "win32": ("dxil", "dxil-asm", "dxbc", "dxbc-asm"),
                  "darwin": ("metallib", "metallib-asm")}
        for name in ("spirv", "spirv-asm", "slangvm", *native[manifest["platform"]]):
            required[f"{name}.validation"] = targets.get(name, {}).get("validation", {})
        for name in ("wgsl-spirv", "wgsl-spirv-asm"):
            if targets.get(name, {}).get("artifact", {}).get("status") == "passed":
                required[f"{name}.validation"] = targets[name]["validation"]
    stage_reports = probes["common"].get("stages", {})
    for target in ("spirv", "dxil", "dxbc"):
        if target == "spirv" or "windows" in probes or targets.get(target, {}).get("artifact", {}).get("status") == "passed":
            required[f"{target}.stages"] = stage_reports.get(target, {})
    if manifest["platform"] == "linux":
        if extended or (probes["common"].get("recipeVersion") == 3 and "backendProbes" in probes["common"]):
            require_cuda(probes["common"])
        for name in ("spirv", "glsl", "cpp"):
            required[f"{name}.validation"] = targets.get(name, {}).get("validation", {})
        for backend, result in probes["common"].get("backendProbes", {}).items():
            for phase in ("validation", "runtime"):
                record = result[phase]
                if record["status"] == "unavailable" and backend == "cuda":
                    continue
                required[f"{backend}.{phase}"] = record
    if "windows" in probes:
        native = probes["windows"]
        hashes = {item["path"]: item["sha256"] for item in manifest.get("artifacts", [])}
        required["hlsl.validation"] = targets.get("hlsl", {}).get("validation", {})
        for target in ("dxil", "dxbc"):
            if probes["common"].get("recipeVersion") == 3:
                digest = hashes.get(f"common/fill.{target}")
                native_digest = native.get(f"{target}_artifact", {}).get("sha256")
                matched = digest and digest == native_digest == hashes.get(f"{native.get('directory')}/fill.{target}")
                required[f"{target}.warpInputMatch"] = {"status": "passed" if matched else "failed"}
            for check in ("identity", "rejection"):
                key = f"{target}_{check}"
                required[key] = native.get(key, {})
        for name in ("warp_build", "dxil_artifact", "dxbc_artifact", "dxil_dump", "dxbc_dump"):
            required[name] = native.get(name, {})
        for api in ("d3d11", "d3d12"):
            required[f"{api}_warp"] = native.get(f"{api}_warp", {})
            required[f"{api}_dispatch"] = native.get(f"{api}_dispatch", {})
    if "macos" in probes:
        native = probes["macos"]
        required["metal.compile"] = native.get("compile", {})
        required["metal.runtime"] = native.get("runtime", {})
        if probes["common"].get("recipeVersion") == 3:
            required["metallib.runtime"] = native.get("library-runtime", {})
    failed = [key for key, record in required.items() if record.get("status") != "passed"]
    if failed:
        raise ValueError("required checks did not pass: " + ", ".join(failed))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--slangc", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--verify", type=Path, metavar="DIR")
    parser.add_argument("--extended", action="store_true",
                        help="Linux only: run trusted CPU and WGSL fixtures and compile CUDA")
    parser.add_argument("--ci", action="store_true", help="enforce required platform checks after saving evidence")
    args = parser.parse_args()
    try:
        if args.verify:
            if args.output or args.slangc or args.extended:
                parser.error("--verify takes no collection options")
            manifest = verify(args.verify)
        else:
            if not args.slangc or not args.output:
                parser.error("provide --slangc PATH --output DIR or --verify DIR")
            manifest = collect(args.slangc, args.output, extended=args.extended)
    except (OSError, ValueError, RecursionError) as error:
        parser.error(str(error))
    print(manifest["platform"], manifest["compilerVersion"], len(manifest["artifacts"]), "files verified")
    for target, phases in manifest["probes"]["common"]["targets"].items():
        print(target, *(f"{key}={value['status']}" for key, value in phases.items()))
    for backend, result in manifest["probes"]["common"].get("backendProbes", {}).items():
        for phase in ("validation", "runtime"):
            record = result[phase]
            print(f"{backend}.{phase}", record["status"], record.get("reason", ""))
    if args.ci:
        try:
            check_required(manifest)
        except ValueError as error:
            parser.error(str(error))


if __name__ == "__main__":
    main()
