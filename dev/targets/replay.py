"""Offline target evidence replay. Use a local, unpacked directory.

    python3 -I dev/targets/replay.py run
    python3 -I dev/targets/replay.py baseline --compare candidate
    python3 -I dev/targets/replay.py run --fixture common/fill.spv > fill.spv

Hashes detect corruption, not provenance. Treat even verified fixtures as untrusted data.
"""

import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import stat
import struct
import sys


SOURCE = Path(__file__).resolve().parents[1] / "playground/renderdoc/fill.comp.slang"
MANIFEST = "manifest.json"
PLATFORMS = {"linux": {"common"}, "darwin": {"common", "macos"}, "win32": {"common", "windows"}}
STAGES = ("vertex", "matching", "mismatch")
LINUX_PROBES = ("cpu", "wgsl", "cuda")
WGSL_WORDS = (7, 10, 13, 16)
CPU_READBACK = b"2 -1 3 4 5 0.5\n"
RECORDS = {"common.json", "windows.json", "macos.json", "common/version.log", "stages/report.json"}
RECORDS.update({
    "common/fill.cu", "common/fill.ptx", "cuda/nvcc.ptx", "cuda/assembled.cubin",
    "cuda/ptxas-negative.ptx", "cuda/nvcc-negative.cu", "cuda/ptxas-negative.log",
    "cuda/nvcc-negative.log", "cuda/dispatch.log", "cuda/nvrtc.log", "cuda/cu.ptx", "cuda/cuh.ptx",
})
MAX_MANIFEST = 4 << 20
MAX_FIXTURE = 64 << 20
MAX_TOTAL = 1 << 30
MAX_ENTRIES = 10000
SHA256 = re.compile("[0-9a-f]{64}")


def _object(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("duplicate JSON key")
    return result


def _number(token):
    value = float(token)
    if not math.isfinite(value):
        raise ValueError("non-finite JSON number")
    return value


def _name(path):
    if not isinstance(path, str) or re.search(r'[\x00-\x1f\\:*?"<>|\ud800-\udfff]', path):
        raise ValueError("invalid artifact path")
    for part in path.split("/"):
        if not part or part.endswith((".", " ")) or re.fullmatch(
            r"(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])", part.split(".")[0]
        ):
            raise ValueError(f"unsafe artifact path: {path!r}")
    return path.casefold()


def parse_json(data):
    return json.loads(data.decode("utf-8"), object_pairs_hook=_object,
                      parse_float=_number, parse_constant=_number)


def _parse(data):
    report = parse_json(data)
    fields = {"schemaVersion", "platform", "compilerVersion", "sourceSha256", "probes", "artifacts"}
    if not isinstance(report, dict) or report.keys() != fields:
        raise ValueError("invalid manifest fields")
    version = report["schemaVersion"]
    if type(version) is not int or version != 1:
        raise ValueError("unsupported schemaVersion")
    for key in ("platform", "compilerVersion", "sourceSha256"):
        if not isinstance(report[key], str) or not report[key].strip():
            raise ValueError(f"invalid {key}")
    if report["sourceSha256"] != hashlib.sha256(SOURCE.read_bytes()).hexdigest():
        raise ValueError("stale sourceSha256")
    probes = report["probes"]
    if not isinstance(probes, dict) or probes.keys() != PLATFORMS.get(report["platform"]):
        raise ValueError("invalid probes")
    if any(not isinstance(result, dict) or not result for result in probes.values()):
        raise ValueError("empty or invalid probe result")
    if not isinstance(report["artifacts"], list):
        raise ValueError("invalid artifacts")
    expected = {}
    seen = {MANIFEST}
    for item in report["artifacts"]:
        if not isinstance(item, dict) or item.keys() != {"path", "sha256"}:
            raise ValueError("invalid artifact entry")
        path, digest = item["path"], item["sha256"]
        key = _name(path)
        if key in seen:
            raise ValueError(f"reserved or duplicate artifact: {path!r}")
        seen.add(key)
        if not isinstance(digest, str) or not SHA256.fullmatch(digest):
            raise ValueError(f"invalid sha256: {path!r}")
        expected[path] = digest
    return report, expected


def _cuda(probe, records, actual, recipe):
    """Check compile controls and historical dispatch without executing bundle contents."""
    checks = probe.get("checks", {})
    commands = probe.get("commands", {})
    runtime = probe["runtime"]
    if not isinstance(checks, dict) or not isinstance(commands, dict):
        raise ValueError("invalid CUDA probe")
    if not checks and not commands and probe["validation"]["status"] != "passed":
        if runtime["status"] != "unavailable":
            raise ValueError("CUDA runtime without checks")
        return
    expected = {"cuda", "ptx"}
    if recipe == 3:
        expected.add("nvrtc")
    if checks.keys() != expected or any(
        not isinstance(c, dict) or c.get("status") not in ("passed", "failed", "unavailable")
        for c in checks.values()
    ):
        raise ValueError("invalid CUDA checks")
    statuses = {c["status"] for c in checks.values()}
    aggregate = next(s for s in ("failed", "passed", "unavailable") if s in statuses)
    if probe["validation"]["status"] != aggregate:
        raise ValueError("inconsistent CUDA validation")

    def command(key, codes):
        result = commands.get(key)
        if not isinstance(result, dict):
            raise ValueError(f"missing CUDA command {key}")
        args = result.get("command")
        code = result.get("exitCode")
        if (type(code) is not int or code not in codes
                or result.get("status") != ("passed" if code == 0 else "failed")
                or result.get("log") != key + ".log" or f"cuda/{key}.log" not in actual
                or not isinstance(args, list) or not args or not all(isinstance(a, str) for a in args)):
            raise ValueError(f"inconsistent CUDA command {key}")
        return args

    ptx = "common/fill.ptx"
    if ptx not in actual and checks["cuda"]["status"] == "passed":
        ptx = "cuda/nvcc.ptx"
    for kind, tool, source, product, corruption, diagnostic in (
        ("cuda", "nvcc", "common/fill.cu", "nvcc.ptx", b"\n#error SLANG_INVALID_CUDA\n", b"SLANG_INVALID_CUDA"),
        ("ptx", "ptxas", ptx, "assembled.cubin",
         b"\n.visible .entry negative() { invalid_slang_ptx; ret; }\n", b"invalid_slang_ptx"),
    ):
        check = checks[kind]
        if check.get("input") != source:
            raise ValueError(f"wrong CUDA input for {tool}")
        if check["status"] != "passed":
            continue
        negative = tool + "-negative"
        bad = negative + Path(source).suffix
        rejected = negative + Path(product).suffix
        args = command(tool, (0,))
        data = records.get(source, b"").removesuffix(b"\0")
        output = records.get("cuda/" + product, b"")
        if kind == "cuda":
            legacy = ["--ptx", "--std=c++17"]
            flags = legacy + ["--gpu-architecture=compute_75"]
            if b"__half" in data:
                flags.append("-DSLANG_CUDA_ENABLE_HALF")
            if (args[1:-3] not in (legacy, flags) or b".entry main_0(" not in output
                    or b"SLANG_globalParams[32]" not in output):
                raise ValueError("inconsistent CUDA nvcc compilation")
        if (len(args) < 4 or args[0].split("/")[-1] != tool
                or not args[-3].endswith("/" + source) or args[-2:] != ["-o", product]
                or command(negative, (1, 255)) != args[:-3] + [bad, "-o", rejected]
                or not data or b"\0" in data or records.get("cuda/" + bad) != data + corruption
                or diagnostic not in records["cuda/" + negative + ".log"] or "cuda/" + rejected in actual
                or (kind == "ptx" and (len(output) < 64 or output[:6] != b"\x7fELF\x02\x01"
                                       or output[18:20] != b"\xbe\x00"))):
            raise ValueError(f"inconsistent CUDA {tool} controls")
    if checks.get("nvrtc", {}).get("status") == "passed":
        args = command("nvrtc", (0,))
        lines = records["cuda/nvrtc.log"].splitlines()
        if (len(args) != 4 or args[1:3] != ["-I", "-B"] or not args[3].endswith("/cuda/compile.py")
                or any(f"common/fill.{ext}" not in actual or
                f"fill.{ext} compiled and rejected invalid stride".encode() not in lines for ext in ("cu", "cuh"))
                or b".entry main_0(" not in records.get("cuda/cu.ptx", b"")
                or b".entry checkHeader(" not in records.get("cuda/cuh.ptx", b"")):
            raise ValueError("inconsistent CUDA NVRTC controls")
    if runtime["status"] == "passed" or ("dispatch" in commands and runtime["status"] == "unavailable"):
        passed = runtime["status"] == "passed"
        args = command("dispatch", (0,) if passed else (77,))
        selected = ptx if checks["ptx"]["status"] == "passed" else "cuda/nvcc.ptx"
        log = records["cuda/dispatch.log"].strip()
        if (aggregate != "passed" or not any(checks[k]["status"] == "passed" for k in ("cuda", "ptx"))
                or len(args) != 5 or args[1:3] != ["-I", "-B"] or not args[3].endswith("/cuda/readback.py")
                or runtime.get("input") != selected or not args[-1].endswith("/" + selected)
                or (passed and log != b"tile: 2 3 4 5 6 7")
                or runtime.get("reason") != (log.decode("utf-8", "replace") or "No CUDA device")):
            raise ValueError("inconsistent CUDA dispatch")


def _cross_check(report, records, actual):
    if actual.get(f"common/{SOURCE.name}") != report["sourceSha256"]:
        raise ValueError("stale bundled shader")
    for name, result in report["probes"].items():
        data = records.get(f"{name}.json")
        if not data or json.dumps(parse_json(data), sort_keys=True) != json.dumps(result, sort_keys=True):
            raise ValueError(f"inconsistent {name} probe")
    common = report["probes"]["common"]
    if "backendProbes" in common:
        checks = common["backendProbes"]
        if (report["platform"] != "linux" or not isinstance(checks, dict)
                or checks.keys() != set(LINUX_PROBES)):
            raise ValueError("invalid Linux backend inventory")
        for backend, probe in checks.items():
            if not isinstance(probe, dict):
                raise ValueError(f"invalid {backend} probe")
            for key in ("validation", "runtime"):
                phase = probe.get(key)
                if not isinstance(phase, dict) or phase.get("status") not in ("passed", "failed", "unavailable"):
                    raise ValueError(f"invalid {backend}.{key} evidence")
                if phase["status"] == "unavailable" and not str(phase.get("reason") or "").strip():
                    raise ValueError(f"missing {backend}.{key} reason")
        _cuda(checks["cuda"], records, actual, common.get("recipeVersion", 1))
        if checks["wgsl"]["runtime"]["status"] == "passed":
            for name in ("wgsl/sequence.slang", "wgsl/invalid.wgsl"):
                if actual.get(name) != hashlib.sha256((Path(__file__).parent / name).read_bytes()).hexdigest():
                    raise ValueError(f"stale {name}")
            expected = hashlib.sha256(struct.pack("<4I", *WGSL_WORDS)).hexdigest()
            if actual.get("wgsl/readback.bin") != expected or checks["wgsl"]["runtime"].get("actual") != list(WGSL_WORDS):
                raise ValueError("inconsistent WGSL readback")
        if checks["cpu"]["runtime"]["status"] == "passed":
            if actual.get("cpu/dispatch.log") != hashlib.sha256(CPU_READBACK).hexdigest():
                raise ValueError("inconsistent CPU readback")
    compiler = common.get("compiler")
    version = records.get("common/version.log", b"").decode("utf-8").strip()
    if (common.get("platform") != report["platform"] or not isinstance(compiler, dict)
            or compiler.get("version") != version or version != report["compilerVersion"]):
        raise ValueError("compiler version or platform mismatch")
    if "stages" in common:
        stages = parse_json(records.get("stages/report.json", b"null"))
        if not isinstance(stages, dict) or stages.get("targets") != common["stages"]:
            raise ValueError("inconsistent stage report")
        for stage in STAGES:
            name = f"{stage}.slang"
            digest = hashlib.sha256((Path(__file__).with_name("stages") / name).read_bytes()).hexdigest()
            sources = stages.get("sources")
            if (not isinstance(sources, dict) or sources.get(name) != digest
                    or actual.get(f"stages/{name}") != digest):
                raise ValueError("stale stage shader")


def _check(info, directory):
    reparse = getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT
    valid = stat.S_ISDIR(info.st_mode) if directory else stat.S_ISREG(info.st_mode) and info.st_nlink == 1
    if reparse or not valid:
        raise ValueError("unsafe file type or link")


def files(root):
    """Walk actual entries only. Never open a path supplied by the manifest or fixture selector."""
    remaining = MAX_ENTRIES

    def visit(path, prefix, parent=None):
        nonlocal remaining
        if prefix.count("/") > 32:
            raise ValueError("directory nesting limit exceeded")
        _check(os.stat(path, dir_fd=parent, follow_symlinks=False), True)
        # Anchor each lookup to its open parent on POSIX. Windows requires a stable tree.
        fd = None
        if os.name == "posix":
            fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW, dir_fd=parent)
        try:
            with os.scandir(fd if fd is not None else path) as entries:
                for entry in entries:
                    remaining -= 1
                    if remaining < 0:
                        raise ValueError("directory entry limit exceeded")
                    name = prefix + entry.name
                    _name(name)
                    # Windows DirEntry.stat always reports st_nlink=0. Query the file
                    # itself to enforce the same single-link rule on every platform.
                    info = (os.stat(entry.path, follow_symlinks=False) if fd is None
                            else entry.stat(follow_symlinks=False))
                    if stat.S_ISDIR(info.st_mode):
                        yield from visit(entry.path, name + "/", fd)
                        continue
                    _check(info, False)
                    flags = os.O_RDONLY | getattr(os, "O_BINARY", 0)
                    if fd is not None:
                        flags |= os.O_NOFOLLOW | os.O_NONBLOCK
                    with os.fdopen(os.open(entry.path, flags, dir_fd=fd), "rb") as stream:
                        _check(os.fstat(stream.fileno()), False)
                        yield name, stream
        finally:
            if fd is not None:
                os.close(fd)

    yield from visit(Path(root), "")


def verified_files(root, limits):
    """Hash the complete inventory once, retaining only bounded, explicitly selected bytes."""
    report = None
    selected = {}
    actual, records = {}, {}
    remaining = MAX_TOTAL
    for name, stream in files(root):
        if name == MANIFEST:
            data = stream.read(MAX_MANIFEST + 1)
            if len(data) > MAX_MANIFEST:
                raise ValueError("manifest too large")
            report, expected = _parse(data)
            continue
        digest = hashlib.sha256()
        if name in RECORDS:
            records[name] = bytearray()
        if name in limits:
            selected[name] = bytearray()
        while chunk := stream.read(1 << 20):
            remaining -= len(chunk)
            if remaining < 0:
                raise ValueError("artifact size limit exceeded")
            digest.update(chunk)
            if name in records:
                if len(records[name]) + len(chunk) > MAX_MANIFEST:
                    raise ValueError("probe record too large")
                records[name].extend(chunk)
            if name in selected:
                if len(selected[name]) + len(chunk) > min(MAX_FIXTURE, limits[name]):
                    raise ValueError("fixture too large")
                selected[name].extend(chunk)
        actual[name] = digest.hexdigest()
    if report is None:
        raise ValueError("missing manifest.json")
    for name in sorted(expected.keys() | actual.keys()):
        if name not in expected:
            raise ValueError(f"unlisted artifact: {name!r}")
        if name not in actual:
            raise ValueError(f"missing artifact: {name!r}")
        if expected[name] != actual[name]:
            raise ValueError(f"sha256 mismatch: {name!r}")
    _cross_check(report, records, actual)
    return report, selected


def verify(root):
    """Return the verified manifest, including foreign-platform probe results."""
    return verified_files(root, {})[0]


def read_fixture(root, path):
    """Return the same bytes that were hashed, only after verifying the entire run."""
    _, selected = verified_files(root, {path: MAX_FIXTURE})
    if path not in selected:
        raise ValueError("unknown fixture")
    return bytes(selected[path])


def compare(before, after):
    """Compare two verified reports, ignoring artifact order and JSON key order."""
    def indexed(report):
        return {item["path"]: item["sha256"] for item in report["artifacts"]}

    def changes(left, right):
        result = {}
        for key in sorted(left.keys() | right.keys()):
            if key not in left:
                result[key] = {"after": right[key]}
            elif key not in right:
                result[key] = {"before": left[key]}
            elif isinstance(left[key], dict) and isinstance(right[key], dict):
                nested = changes(left[key], right[key])
                if nested:
                    result[key] = nested
            elif json.dumps(left[key], sort_keys=True) != json.dumps(right[key], sort_keys=True):
                result[key] = {"before": left[key], "after": right[key]}
        return result

    metadata = ("platform", "compilerVersion", "sourceSha256")
    return {
        "metadata": changes({k: before[k] for k in metadata}, {k: after[k] for k in metadata}),
        "probes": changes(before["probes"], after["probes"]),
        "artifacts": changes(indexed(before), indexed(after)),
    }


def main(argv=None):
    parser = argparse.ArgumentParser(description="Verify local evidence. Exit 0: valid/equal, 1: differences, 2: error.")
    parser.add_argument("directory", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--compare", type=Path, help="compare with another verified run")
    mode.add_argument("--fixture", help="write a verified artifact to redirected stdout")
    args = parser.parse_args(argv)
    try:
        if args.fixture is not None:
            if sys.stdout.isatty():
                raise ValueError("redirect binary fixture output")
            sys.stdout.buffer.write(read_fixture(args.directory, args.fixture))
            return 0
        report = verify(args.directory)
        if args.compare is not None:
            diff = compare(report, verify(args.compare))
            print(json.dumps(diff, sort_keys=True, indent=2))
            return int(any(diff.values()))
        print(json.dumps(report, sort_keys=True, indent=2))
        return 0
    except (OSError, ValueError, RecursionError) as error:
        parser.error(ascii(str(error)))


if __name__ == "__main__":
    sys.exit(main())
