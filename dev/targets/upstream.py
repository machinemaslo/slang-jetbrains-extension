"""Replay a fixed subset of upstream reflection tests using the installed Slang CLI."""

import argparse
import json
from pathlib import Path
import re
import subprocess
import tempfile

from ..test_target_reflection import COMPILER
from .replay import parse_json


REVISION = "4f66408b3dee5a1d7e6200326b48eb4603b306e7"
VERSION = "2026.22"
CASES = {
    "attribute": 1, "buffer-layout": 2, "cross-compile": 1, "default-space": 1,
    "explicit-register-space": 1, "global-type-params": 1, "matrix-layout": 2,
    "mix-explicit-and-implicit-spaces": 1, "parameter-block": 3, "parameter-block-explicit-space": 1,
    "reflect-static": 1, "structured-buffer": 1, "texture-resource-type": 1,
    "type-layout-sizes": 1, "used-parameters": 1,
}
DIRECTIVE = re.compile(r"^//TEST(?:\(smoke\))?:REFLECTION:(.+)$", re.M)
ARGUMENT = re.compile(r"-(?:profile|target|stage|entry|no-codegen|matrix-layout-(?:column|row)-major"
                      r"|D__SLANG__|warnings-disable)|[a-zA-Z0-9_,]+")


def read_pinned(checkout, file, suite="reflection"):
    return subprocess.check_output(
        ["git", "-C", checkout, "show", f"{REVISION}:tests/{suite}/{file}"], timeout=15)


def torch_bindings(checkout, compiler, filecheck):
    """Check generated binding declarations and diagnostic output without loading Torch or CUDA."""
    passed = []
    for case, prefix, code in (("autopybind-basic", "TORCH", 0), ("torch-entrypoint-bodyless", "CHECK", 255)):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / f"{case}.slang"
            path.write_bytes(read_pinned(checkout, path.name, "autodiff"))
            output = path.with_suffix(".cpp")
            result = subprocess.run([compiler, path, "-target", "torch", "-line-directive-mode", "none", "-o", output],
                                    cwd=temp, capture_output=True, timeout=30)
            if result.returncode != code or (code and output.exists()):
                raise ValueError(f"{case}: unexpected compiler result {result.returncode}: {result.stderr!r}")
            subprocess.run([filecheck, f"--check-prefix={prefix}", path], cwd=temp, check=True,
                           timeout=15, input=result.stderr if code else output.read_bytes())
            passed.append(case)
    return passed


def golden(data):
    prefix = b"result code = 0\nstandard error = {\n}\nstandard output = {\n"
    if not data.startswith(prefix) or not data.rstrip().endswith(b"}"):
        raise ValueError("unexpected upstream output envelope")
    return parse_json(data[len(prefix):].rstrip()[:-1])


def replay(checkout, compiler):
    version = subprocess.check_output([compiler, "-version"], stderr=subprocess.STDOUT, timeout=15).decode().strip()
    if version != VERSION:
        raise ValueError(f"expected Slang {VERSION}, found {version}")
    passed, warnings = [], {}
    for case, count in CASES.items():
        filename = f"{case}.slang"
        source = read_pinned(checkout, filename)
        directives = DIRECTIVE.findall(source.decode())
        if len(directives) != count:
            raise ValueError(f"{case}: expected {count} reflection directives")
        for index, directive in enumerate(directives):
            args = directive.split()
            if not all(ARGUMENT.fullmatch(arg) for arg in args):
                raise ValueError(f"unsupported upstream recipe: {args}")
            suffix = f".{index}" if index else ""
            name = filename + suffix
            expected = golden(read_pinned(checkout, name + ".expected"))
            with tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                (root / filename).write_bytes(source)
                result = subprocess.run([compiler, filename, *args, "-reflection-json", "actual.json", "-o", "output"],
                                        cwd=root, timeout=30, capture_output=True)
                if result.returncode:
                    raise ValueError(f"{name}: {result.stderr.decode(errors='replace')}")
                # slang-reflection-test prints diagnostics on failure only. Keep CLI warnings visible.
                if result.stderr.strip():
                    warnings[name] = result.stderr.decode(errors="replace")
                actual = parse_json((root / "actual.json").read_bytes())
                if json.dumps(actual, sort_keys=True) != json.dumps(expected, sort_keys=True):
                    raise ValueError(f"{name}: reflection differs from the pinned upstream output")
            passed.append(name)
    return {"revision": REVISION, "compiler": version, "passed": passed, "warnings": warnings}


def native_tests(checkout, executable, expected):
    """Only for a trusted native build in a clean pinned checkout."""
    head = subprocess.check_output(["git", "-C", checkout, "rev-parse", "HEAD"], text=True, timeout=15).strip()
    if head != REVISION:
        raise ValueError("slang-test requires the pinned checkout")
    paths = [f"tests/reflection/{name}.slang" for name in CASES]
    subprocess.run(["git", "-C", checkout, "diff", "--quiet", "HEAD", "--", "tests/reflection"],
                   check=True, timeout=15)
    result = subprocess.run([executable.absolute(), "-skip-api-detection", "-api", "none", *paths],
                            cwd=checkout, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=120)
    passed = re.findall(r"passed test: 'tests/reflection/([^']+)'", result.stdout)
    if result.returncode or sorted(passed) != sorted(expected):
        raise ValueError(f"unexpected slang-test result:\n{result.stdout[-3000:]}")
    return result.stdout


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkout", type=Path)
    parser.add_argument("--slangc", type=Path, default=Path(COMPILER))
    parser.add_argument("--slang-test", type=Path, help="also run the matching locally built upstream test runner")
    parser.add_argument("--filecheck", type=Path, help="also check Linux Torch binding fixtures using LLVM FileCheck")
    args = parser.parse_args()
    report = replay(args.checkout, args.slangc.absolute())
    if args.slang_test:
        report["native"] = native_tests(args.checkout, args.slang_test, report["passed"])
    if args.filecheck:
        report["torch"] = torch_bindings(args.checkout, args.slangc.absolute(), args.filecheck.absolute())
    print(json.dumps(report, indent=2))
