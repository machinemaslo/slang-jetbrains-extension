"""Collect target evidence in an empty directory, or check a copied bundle offline."""

import argparse
import importlib
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys

if __package__:
    from . import evidence
else:
    import evidence


# File-producing shader targets for the compute fixture. Host programs and
# callable targets require different inputs and a different success criterion.
OUTPUTS = {
    "spirv": "spv", "glsl": "glsl", "hlsl": "hlsl", "dxil": "dxil", "dxbc": "dxbc",
    "metal": "metal", "metallib": "metallib", "wgsl": "wgsl", "wgsl-spirv": "wgsl.spv",
    "cpp": "cpp", "cuda": "cu", "ptx": "ptx", "cuobj": "cubin", "llvm-shader-ir": "ll",
    "object-code": "o",
}
PROFILES = {"dxil": "sm_6_0", "dxbc": "sm_5_0"}
VALIDATED_OUTPUTS = {"glsl": "glsl.spv", "hlsl": "hlsl.dxil"}


def invoke(directory, key, *args):
    command = list(map(str, args))
    log = directory / f"{key}.log"
    result = {"command": command, "log": log.name, "status": "failed"}
    with log.open("xb") as stream:
        try:
            proc = subprocess.run(command, cwd=directory, timeout=90, stdout=stream, stderr=subprocess.STDOUT)
            result["exitCode"] = proc.returncode
            if proc.returncode == 0:
                result["status"] = "passed"
        except FileNotFoundError as error:
            result.update(status="missing", reason=str(error))
        except (OSError, subprocess.TimeoutExpired) as error:
            result["reason"] = str(error)
    return result, log.read_text(encoding="utf-8", errors="replace").strip()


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
        header = stream.read(20)
    if path.suffix == ".spv" and (len(header) < 20 or path.stat().st_size % 4 or header[:4] != b"\x03\x02#\x07"):
        raise ValueError("bad SPIR-V header or length")
    if path.suffix in (".dxbc", ".dxil") and header[:4] != b"DXBC":
        raise ValueError("missing DirectX container")


def recipe(slangc, target, frontend):
    args = [slangc, evidence.SOURCE.name, "-entry", "main", "-stage", "compute", "-target", target]
    if target in PROFILES:
        args.extend(["-profile", PROFILES[target]])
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


def validator_recipe(target, filename):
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


def validate(directory, tools, target, artifact):
    if artifact["status"] != "passed":
        return {"status": "skipped", "reason": "no artifact"}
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
    result, _ = invoke(directory, f"{target}.validation", info["command"][0], *args)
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
            record["validation"] = validate(directory, tools, target, artifact)
    return {"platform": sys.platform, "machine": platform.machine(), "cwd": str(directory),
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


def check_validation(directory, target, record, tools):
    artifact, result = record["artifact"], record["validation"]
    name, args = validator_recipe(target, artifact.get("output"))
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
    check_command(directory, result, f"{target}.validation", [path, *args])
    if target in VALIDATED_OUTPUTS and result["status"] == "passed":
        if result["output"] != VALIDATED_OUTPUTS[target]:
            raise ValueError(f"wrong {target} validator output")
        check_output(directory / result["output"])


def verify(output):
    manifest = evidence.verify(output)
    common = manifest["probes"]["common"]
    directory = output / "common"
    advertised = target_names((directory / "targets.log").read_text(encoding="utf-8", errors="replace"))
    try:
        targets = common["targets"]
        compiler = common["compiler"]["command"][0]
        check_command(directory, common["compiler"], "version", [compiler, "-version"])
        check_command(directory, common["help"], "targets", [compiler, "-h", "target"])
        if (common["compiler"]["status"] != "passed" or common["help"]["status"] != "passed"
                or not re.fullmatch("[0-9a-f]{64}", common["compiler"]["sha256"])):
            raise ValueError("invalid compiler identity")
        if not isinstance(targets, dict) or sorted(targets) != advertised:
            raise ValueError("incomplete target coverage")
        for target, record in targets.items():
            phases = {"noCodegen", "artifact", "validation"} if target in OUTPUTS else {"noCodegen"}
            if not isinstance(record, dict) or set(record) != phases:
                raise ValueError(f"incomplete phases for {target}")
            for phase in phases - {"validation"}:
                result = record[phase]
                frontend = phase == "noCodegen"
                key, filename, args = recipe(compiler, target, frontend)
                check_command(directory, result, key, args)
                if result["status"] == "passed":
                    if result["output"] != filename:
                        raise ValueError(f"wrong {target} {phase} output")
                    (check_reflection if frontend else check_output)(directory / filename)
            if "validation" in phases:
                check_validation(directory, target, record, common["tools"])
    except (KeyError, IndexError, TypeError) as error:
        raise ValueError("malformed common probe") from error
    return manifest


def collect(slangc, output):
    slangc = slangc.absolute()
    output.mkdir(parents=True, exist_ok=True)
    if output.is_symlink() or any(output.iterdir()):
        raise ValueError("output must be an empty directory")
    output = output.resolve()
    source_hash = evidence.sha256(evidence.SOURCE)
    common = common_probe(slangc, output / "common")
    revision = os.environ.get("GITHUB_SHA", "")
    if re.fullmatch("[0-9a-f]{40}", revision):
        common["githubSha"] = revision
    probes = {"common": common}
    native = evidence.NATIVE.get(sys.platform)
    if native:
        module = importlib.import_module(f".{native}", __package__) if __package__ else importlib.import_module(native)
        probes[native] = module.probe(slangc, output, evidence.SOURCE)
    for name, result in probes.items():
        path = output / f"{name}.json"
        if not path.exists():
            evidence.save(path, result)
    manifest = {"schemaVersion": 1, "platform": sys.platform, "compilerVersion": common["compiler"]["version"],
                "sourceSha256": source_hash, "probes": probes, "artifacts": evidence.inventory(output)}
    evidence.save(output / "manifest.json", manifest)
    return verify(output)


def check_required(manifest):
    probes = manifest["probes"]
    targets = probes["common"]["targets"]
    required = {name: targets.get(name, {}).get("artifact", {}) for name in ("spirv", "glsl", "hlsl", "metal", "wgsl")}
    if manifest["platform"] == "linux":
        for name in ("spirv", "glsl", "cpp"):
            required[f"{name}.validation"] = targets.get(name, {}).get("validation", {})
    if "windows" in probes:
        native = probes["windows"]
        required["hlsl.validation"] = targets.get("hlsl", {}).get("validation", {})
        for name in ("warp_build", "dxil_artifact", "dxbc_artifact", "dxil_dump", "dxbc_dump"):
            required[name] = native.get(name, {})
        for api in ("d3d11", "d3d12"):
            capability = native.get(f"{api}_warp", {})
            if capability.get("status") == "missing":
                print(f"{api} WARP unavailable; dispatch unverified")
            else:
                required[f"{api}_dispatch"] = native.get(f"{api}_dispatch", {})
    if "macos" in probes:
        native = probes["macos"]
        required["metal.compile"] = native.get("compile", {})
        runtime = native.get("runtime", {})
        if runtime.get("status") == "unavailable":
            print("Metal runtime unverified:", runtime.get("reason"))
        else:
            required["metal.runtime"] = runtime
    failed = [key for key, record in required.items() if record.get("status") != "passed"]
    if failed:
        raise ValueError("required checks did not pass: " + ", ".join(failed))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--slangc", type=Path)
    parser.add_argument("--output", type=Path)
    parser.add_argument("--verify", type=Path, metavar="DIR")
    parser.add_argument("--ci", action="store_true", help="enforce required platform checks after saving evidence")
    args = parser.parse_args()
    try:
        if args.verify:
            if args.output or args.slangc:
                parser.error("--verify takes no compiler or output")
            manifest = verify(args.verify)
        else:
            if not args.slangc or not args.output:
                parser.error("provide --slangc PATH --output DIR or --verify DIR")
            manifest = collect(args.slangc, args.output)
    except (OSError, ValueError, RecursionError) as error:
        parser.error(str(error))
    print(manifest["platform"], manifest["compilerVersion"], len(manifest["artifacts"]), "files verified")
    for target, phases in manifest["probes"]["common"]["targets"].items():
        print(target, *(f"{key}={value['status']}" for key, value in phases.items()))
    if args.ci:
        try:
            check_required(manifest)
        except ValueError as error:
            parser.error(str(error))


if __name__ == "__main__":
    main()
