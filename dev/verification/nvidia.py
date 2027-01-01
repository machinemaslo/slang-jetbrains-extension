"""Compile the multi-record fixture and check its ABI without loading device code."""

import os
from pathlib import Path
import shutil

from dev.targets import cuda, evidence
from dev.targets.commands import invoke
from .model import ROOT
from .toolchains import SLANG, version


SOURCE = ROOT / "dev/targets/cuda/guarded.slang"


def check_layout(reflection):
    def layout(fields):
        return [(f["name"], f["binding"]["offset"], f["binding"]["size"]) for f in fields]

    try:
        entry, = reflection["entryPoints"]
        params = reflection["parameters"]
        tile = params[0]["type"]["resultType"]
        if (entry["name"] == "main" and entry["stage"] == "compute" and entry["threadGroupSize"] == [2, 1, 1]
                and layout(params) == [("tiles", 0, 16), ("settings", 16, 8), ("material", 24, 8)]
                and layout(tile["fields"]) == [("scale", 0, 4), ("tint", 16, 16), ("weight", 32, 4)]
                and tile["sizes"] == [{"kind": "uniform", "value": 48, "alignment": 16}]):
            return
    except (KeyError, IndexError, TypeError, ValueError):
        pass
    raise ValueError("guarded CUDA layout or launch mismatch")


def compile_fixture(output):
    output = output.absolute()
    output.mkdir(parents=True, exist_ok=False)
    compiler = Path(os.environ["SLANGC"]).absolute()
    if version(compiler) != SLANG["version"]:
        raise ValueError("unexpected Slang version")
    shutil.copyfile(SOURCE, output / SOURCE.name)
    result, log = invoke(output, "compiler", compiler, SOURCE.name, "-entry", "main", "-stage", "compute",
                         "-target", "ptx", "-o", "guarded.ptx", "-reflection-json", "reflection.json")
    evidence.save(output / "compiler.json", result)
    if result["status"] != "passed":
        raise ValueError(f"PTX compilation failed: {log[-500:]}")
    reflection = output / "reflection.json"
    check_layout(evidence.load(reflection))
    result, log = invoke(output, "source", compiler, SOURCE.name, "-entry", "main", "-stage", "compute",
                         "-target", "cuda", "-o", "guarded.cu", "-reflection-json", "cuda-reflection.json")
    evidence.save(output / "source.json", result)
    if result["status"] != "passed":
        raise ValueError(f"CUDA generation failed: {log[-500:]}")
    check_layout(evidence.load(output / "cuda-reflection.json"))
    ptx = output / "guarded.ptx"
    commands = {}
    checks = {"nvcc": cuda.validate(output, commands, "cuda", output / "guarded.cu", shutil.which("nvcc")),
              "ptxas": cuda.validate(output, commands, "ptx", ptx, shutil.which("ptxas"))}
    evidence.save(output / "assembly.json", {"checks": checks, "commands": commands})
    for validation in checks.values():
        if validation["status"] != "passed":
            raise ValueError(validation["reason"])
    identity = {"compiler": evidence.sha256(compiler), "version": SLANG["version"],
                "source": evidence.sha256(SOURCE), "ptx": evidence.sha256(ptx), "reflection": evidence.sha256(reflection),
                "cuda": evidence.sha256(output / "guarded.cu"), "nvcc": evidence.sha256(output / "nvcc.ptx")}
    evidence.save(output / "inputs.json", identity)
    return identity
