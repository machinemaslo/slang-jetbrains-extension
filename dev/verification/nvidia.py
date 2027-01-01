"""Prepare only fresh, local PTX. The remote session needs Python and a CUDA driver."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys

from dev.targets import cuda, evidence
from dev.targets.commands import invoke
from . import oracle
from .toolchains import SLANG, environment, version


HELPER = Path(cuda.__file__).with_name("cuda") / "readback.py"
SOURCE = HELPER.with_name("guarded.slang")
PREFIX = "SLANG_CUDA_RESULT="


def payload(output, nvcc=False):
    output = output.absolute()
    output.mkdir(parents=True, exist_ok=False)
    compiler = Path(os.environ["SLANGC"]).absolute()
    if version(compiler) != SLANG["version"]:
        raise ValueError("unexpected Slang version")
    shutil.copyfile(SOURCE, output / SOURCE.name)
    target, filename = ("cuda", "guarded.cu") if nvcc else ("ptx", "guarded.ptx")
    result, log = invoke(output, "compiler", compiler, SOURCE.name, "-entry", "main", "-stage", "compute",
                         "-target", target, "-o", filename, "-reflection-json", "reflection.json")
    evidence.save(output / "compiler.json", result)
    if result["status"] != "passed":
        raise ValueError(f"PTX compilation failed: {log[-500:]}")
    reflection = output / "reflection.json"
    oracle.check_layout(evidence.load(reflection))
    ptx = output / filename
    commands = {}
    if nvcc:
        check = cuda.validate(output, commands, "cuda", ptx, shutil.which("nvcc"))
        if check["status"] != "passed":
            raise ValueError(check["reason"])
        ptx = output / "nvcc.ptx"
    validation = cuda.validate(output, commands, "ptx", ptx, shutil.which("ptxas"))
    evidence.save(output / "assembly.json", {"validation": validation, "commands": commands})
    if validation["status"] != "passed":
        raise ValueError(validation["reason"])
    helper = HELPER.read_bytes()
    identity = {"recipe": 4, "producer": "nvcc" if nvcc else "slang", "compiler": evidence.sha256(compiler),
                "nonce": secrets.token_hex(16), "version": SLANG["version"],
                "source": evidence.sha256(SOURCE), "ptx": evidence.sha256(ptx), "reflection": evidence.sha256(reflection),
                "helper": hashlib.sha256(helper).hexdigest()}
    if nvcc:
        identity["nvcc"] = evidence.sha256(Path(shutil.which("nvcc")))
    evidence.save(output / "inputs.json", identity)
    script = f"""import base64, hashlib, json, pathlib, subprocess, sys, tempfile
with tempfile.TemporaryDirectory() as tmp:
    root = pathlib.Path(tmp)
    identity = {identity!r}
    for name, key, encoded in [
        ('readback.py', 'helper', {base64.b64encode(helper)!r}),
        ('fill.ptx', 'ptx', {base64.b64encode(cuda.read_artifact(ptx))!r}),
    ]:
        data = base64.b64decode(encoded, validate=True)
        if hashlib.sha256(data).hexdigest() != identity[key]:
            raise ValueError('input mismatch')
        (root / name).write_bytes(data)
    proc = subprocess.run([sys.executable, '-IB', 'readback.py', 'fill.ptx', '--guarded'], cwd=root,
                          capture_output=True, text=True, timeout=90)
    print({PREFIX!r} + json.dumps(dict(identity=identity, code=proc.returncode,
                                 stdout=proc.stdout[:5000], stderr=proc.stderr[:1024])))
"""
    return script, identity


def verify(text, identity):
    rows = [line[len(PREFIX):] for line in text.splitlines() if line.startswith(PREFIX)]
    if len(rows) != 1 or len(rows[0]) > 8192:
        raise ValueError("missing, duplicate or oversized CUDA result")
    result = evidence.replay.parse_json(rows[0].encode())
    if (not isinstance(result, dict) or result.keys() != {"identity", "code", "stdout", "stderr"}
            or result.get("identity") != identity
            or type(result.get("code")) is not int or not isinstance(result.get("stdout"), str)
            or not isinstance(result.get("stderr"), str)):
        raise ValueError("CUDA identity or result mismatch")
    if type(identity.get("recipe")) is not int or identity["recipe"] != 4:
        raise ValueError("unknown CUDA recipe")
    if result["code"] == 77:
        status = "unavailable"
    elif result["code"] == 0 and not result["stderr"]:
        observation = evidence.replay.parse_json(result["stdout"].encode())
        result["padding"] = oracle.verify(observation, identity["ptx"])
        status = "passed"
    else:
        status = "failed"
    return dict(result, status=status)


def replay(root, response=None):
    """Verify recorded data against this checkout. No compiler or driver calls."""
    limits = {"inputs.json": 2048, "result.json": 8192, "guarded.ptx": 4 << 20, "nvcc.ptx": 4 << 20,
              "reflection.json": 1 << 20, SOURCE.name: 65536}
    selected = {}
    for name, stream in evidence.replay.files(root):
        if name in limits:
            data = stream.read(limits[name] + 1)
            if len(data) > limits[name]:
                raise ValueError("oversized CUDA evidence")
            selected[name] = data
    identity = evidence.replay.parse_json(selected.get("inputs.json", b"null"))
    if not isinstance(identity, dict) or identity.get("producer") not in ("slang", "nvcc"):
        raise ValueError("invalid PTX producer")
    hashes = {"compiler", "helper", "ptx", "source", "reflection"}
    if identity["producer"] == "nvcc":
        hashes.add("nvcc")
    if (identity.keys() != hashes | {"nonce", "version", "producer", "recipe"}
            or not isinstance(identity["nonce"], str) or not re.fullmatch("[0-9a-f]{32}", identity["nonce"])
            or any(not isinstance(identity[k], str) or not evidence.replay.SHA256.fullmatch(identity[k]) for k in hashes)):
        raise ValueError("invalid CUDA identity")
    reflection = selected.get("reflection.json", b"")
    if (selected.get(SOURCE.name) != SOURCE.read_bytes()
            or hashlib.sha256(reflection).hexdigest() != identity["reflection"]):
        raise ValueError("CUDA source or reflection changed")
    oracle.check_layout(evidence.replay.parse_json(reflection))
    ptx = selected.get("guarded.ptx" if identity["producer"] == "slang" else "nvcc.ptx")
    if (not ptx or identity.get("ptx") != hashlib.sha256(ptx).hexdigest()
            or identity.get("source") != evidence.sha256(SOURCE) or identity.get("version") != SLANG["version"]
            or identity.get("helper") != evidence.sha256(HELPER)):
        raise ValueError("stale CUDA evidence")
    if b"\0" in ptx.removesuffix(b"\0"):
        raise ValueError("embedded NUL in recorded PTX")
    cuda.check_ptx(ptx)
    if response is None:
        response = PREFIX + json.dumps(evidence.replay.parse_json(selected.get("result.json", b"")))
    return verify(response, identity)


def notebook(root, tools):
    # Generate in a subprocess with the same private tool paths as a CLI run.
    root.mkdir(parents=True, exist_ok=True)
    path = root / "cuda.ipynb"
    subprocess.run([sys.executable, "-B", "-m", "dev.verification.nvidia", path, "--notebook"],
                   env=environment(tools), check=True, timeout=300)
    print(f"Prepared {path}. Review it, select a free GPU in Colab, run the cell, then delete the runtime.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--notebook", action="store_true")
    mode.add_argument("--colab")
    mode.add_argument("--compile-only", action="store_true")
    parser.add_argument("--session")
    parser.add_argument("--nvcc", action="store_true")
    args = parser.parse_args()
    if args.notebook:
        directory = args.output.parent / "evidence" / secrets.token_hex(12)
        script, identity = payload(directory)
        print("Keep this input directory to check the returned result:", directory)
        evidence.save(args.output, {"nbformat": 4, "nbformat_minor": 4, "metadata": {},
            "cells": [
                {"cell_type": "markdown", "metadata": {}, "source": [
                    "Use a free GPU session. This runs the guarded Slang fixture and CUDA readback helper. "
                    "No account tokens or external installs are needed. Disconnect and delete the runtime afterwards. "
                    f"PTX SHA-256: `{identity['ptx']}`"]},
                {"cell_type": "code", "metadata": {}, "execution_count": None, "outputs": [],
                 "source": script.splitlines(keepends=True)},
            ]})
        return 0
    script, identity = payload(args.output, args.nvcc)
    if args.compile_only:
        print("Guarded CUDA layout and assembly passed:", identity["ptx"])
        return 0
    if args.colab:
        command = [args.colab, "exec", "--timeout", "120"]
        if args.session:
            command.extend(["-s", args.session])
    else:
        command = [sys.executable, "-IB", "-"]
    proc = subprocess.run(command, input=script, text=True, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL if args.colab else None, timeout=180, check=True)
    rows = [line[len(PREFIX):] for line in proc.stdout.splitlines() if line.startswith(PREFIX)]
    if len(rows) == 1 and len(rows[0]) <= 8192:
        (args.output / "result.json").write_text(rows[0], encoding="utf-8")
    result = verify(proc.stdout, identity)
    print("CUDA", result["status"], ascii(result["stdout"]), ascii(result["stderr"]))
    return {"passed": 0, "failed": 1, "unavailable": 77}[result["status"]]


if __name__ == "__main__":
    sys.exit(main())
