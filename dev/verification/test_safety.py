from dataclasses import asdict
from hashlib import sha256
import struct
import unittest

from . import coverage, safety, safety_controls, toolchains
from .workgroup import inspect_write


def fixture_report():
    artifacts = []
    for target, limit, opt, debug in safety.cases():
        source = safety.LOCAL if limit is None else safety.SOURCE.replace("i < 64", f"i < {limit}")
        row = {"target": target, "limit": limit, "optimization": opt, "debug": debug,
               "compilerNs": 10, "validatorNs": 10, "downstreamNs": 10, "bytes": 256,
               "source": sha256(source.encode()).hexdigest(), "artifact": "1" * 64, "product": "2" * 64}
        if target == "spirv":
            row.update(analysisNs=1, write=asdict(safety.expected(limit, debug)))
        artifacts.append(row)
    controls = {}
    for target in coverage.TARGETS:
        controls[target] = {}
        for name, good, changed in safety_controls.controls():
            codes = safety_controls.expected_codes(target, name)
            controls[target][name] = [
                {"codes": diagnostics, "ns": 100, "source": sha256(source.encode()).hexdigest(),
                 "exit": 255 if diagnostics and diagnostics != ["E41030"] else 0}
                for source, diagnostics in zip((good, changed), codes)
            ]
    return {"schema": 1, "compiler": toolchains.SLANG["version"], "artifacts": artifacts,
            "tools": dict.fromkeys(safety.TOOLS, "version"), "controls": controls}


class SafetyTest(unittest.TestCase):
    def test_invalid_module_framing(self):
        header = struct.pack("<5I", 0x07230203, 0x10500, 0, 5, 0)
        for data in (b"", header, header + b"x", header + struct.pack("<I", 0),
                     header + struct.pack("<I", 0xffff0001), header + b"\0" * 262144):
            with self.assertRaises(ValueError):
                inspect_write(data, "a.slang", "")

    def test_gate_rejects_partial_or_contradictory_evidence(self):
        safety.validate_matrix(fixture_report())
        for mutate in (
            lambda r: r["artifacts"].pop(),
            lambda r: r["artifacts"].append(r["artifacts"][0]),
            lambda r: r["artifacts"][0]["write"].update(offending=[32]),
            lambda r: r["artifacts"][2]["write"].update(location=[6, 5]),
            lambda r: r["artifacts"][0].update(validatorNs=True),
            lambda r: r["controls"].pop("cuda"),
            lambda r: r["controls"]["wgsl"]["division"][1].update(codes=[]),
            lambda r: r["controls"]["cpp"]["barrier"].reverse(),
            lambda r: r["controls"]["dxbc"]["shift"][1].update(exit=255),
        ):
            report = fixture_report()
            mutate(report)
            with self.assertRaises(ValueError):
                safety.validate_matrix(report)
