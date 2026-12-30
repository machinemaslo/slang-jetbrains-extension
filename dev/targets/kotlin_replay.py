"""Prepare verified binary fixtures for RecordedTargetTest, entirely offline.

    python3 -I dev/targets/kotlin_replay.py --bundles runs --output fixtures
"""

import argparse
from pathlib import Path
import sys

if __package__:
    from . import replay
else:
    # Isolated mode excludes the script directory. Only import from this checkout.
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import replay


TARGETS = ("spirv", "dxil", "dxbc")
DETAILS = {"wgsl": "wgsl", "metallib": "metallib", "ptx": "ptx", "llvm-shader-ir": "ll"}
STAGES = replay.STAGES
MAX_INTERFACE_BYTES = 4 << 20


def bundles(root):
    replay._check(root.lstat(), True)
    if (root / replay.MANIFEST).exists():
        yield root
        return
    for child in root.iterdir():
        if child.is_dir() or child.is_symlink():
            replay._check(child.lstat(), True)
            if (child / replay.MANIFEST).exists() or (child / "stages").exists():
                yield child


def fixtures(root, manifest, selected):
    hashes = {item["path"]: item["sha256"] for item in manifest["artifacts"]}

    def read(name):
        if name not in selected:
            raise ValueError(f"unknown fixture: {name}")
        return selected[name]

    common = manifest["probes"]["common"]
    report = common.get("stages")
    if not isinstance(report, dict) or report.keys() != set(TARGETS):
        raise ValueError("invalid stage targets")
    result = {}
    for target in TARGETS:
        record = report[target]
        if not isinstance(record, dict) or record.get("status") not in ("passed", "failed", "missing"):
            raise ValueError(f"invalid stage status: {target}")
        if record["status"] != "passed":
            continue
        details = record.get("fixtures")
        if "fixtures" in record and (not isinstance(details, dict) or details.keys() != set(STAGES)):
            raise ValueError(f"invalid stage inventory: {target}")
        for stage in STAGES:
            path = f"{target}/{stage}.bin"
            data = read(f"stages/{path}")
            if not 0 < len(data) <= MAX_INTERFACE_BYTES:
                raise ValueError(f"invalid binary size: {path}")
            if details is not None:
                item = details[stage]
                if (not isinstance(item, dict) or item.get("status") != "passed"
                        or item.get("output") != f"{stage}.bin"
                        or item.get("sha256") != hashes[f"stages/{path}"]):
                    raise ValueError(f"inconsistent stage fixture: {path}")
            result[path] = data
        if details and all(item.get("stripped", {}).get("status") == "passed" for item in details.values()):
            for stage in STAGES:
                path = f"{target}/{stage}.stripped.bin"
                stripped = details[stage]["stripped"]
                data = read(f"stages/{path}")
                if (not data or stripped.get("output") != f"{stage}.stripped.bin"
                        or stripped.get("sha256") != hashes[f"stages/{path}"]):
                    raise ValueError(f"inconsistent stripped fixture: {path}")
                result[path] = data
    if not result:
        raise ValueError(f"no passed stage triples: {root}")
    if "targets" in common and report["spirv"]["status"] == "passed":
        fill = common["targets"].get("spirv", {})
        if (fill.get("validation", {}).get("status") != "passed"
                or fill.get("artifact", {}).get("output") != "fill.spv"):
            raise ValueError("missing validated SPIR-V buffer fixture")
        result["spirv/fill.bin"] = read("common/fill.spv")
        for target, suffix in DETAILS.items():
            artifact = common["targets"].get(target, {}).get("artifact", {})
            if artifact.get("status") != "passed":
                continue
            name = f"fill.{suffix}"
            if artifact.get("output") != name:
                raise ValueError(f"unexpected {target} output")
            result[f"details/{target}.bin"] = read(f"common/{name}")
    return result


def prepare(root, output):
    if output.exists():
        replay._check(output.lstat(), True)
        if any(output.iterdir()):
            raise ValueError("output directory must be empty")

    verified = {}
    limits = {f"stages/{target}/{stage}{suffix}.bin": MAX_INTERFACE_BYTES
              for target in TARGETS for stage in STAGES for suffix in ("", ".stripped")}
    limits["common/fill.spv"] = MAX_INTERFACE_BYTES
    limits.update({f"common/fill.{suffix}": MAX_INTERFACE_BYTES for suffix in DETAILS.values()})
    for bundle in bundles(root):
        manifest, selected = replay.verified_files(bundle, limits)
        platform = manifest["platform"]
        if platform in verified:
            raise ValueError(f"duplicate platform: {platform}")
        verified[platform] = fixtures(bundle, manifest, selected)
    if not verified:
        raise ValueError("no bundles found")

    output.mkdir(parents=True, exist_ok=True)
    for platform, binaries in verified.items():
        directory = output / platform
        directory.mkdir()
        for path, data in binaries.items():
            destination = directory / path
            destination.parent.mkdir(exist_ok=True)
            with destination.open("xb") as stream:
                stream.write(data)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundles", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        prepare(args.bundles, args.output)
    except (OSError, ValueError, RecursionError) as error:
        parser.error(ascii(str(error)))


if __name__ == "__main__":
    main()
