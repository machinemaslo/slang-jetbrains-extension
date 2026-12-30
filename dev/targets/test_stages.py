"""Stage collection checks with synthetic tool output; no SDK required."""

import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import stages
else:
    import stages


def listing(name):
    model, storage = ("Vertex", "Output") if name == "vertex" else ("Fragment", "Input")
    width = 3 if name == "mismatch" else 2
    return f"""OpEntryPoint {model} %2 "main" %9
               OpDecorate %9 Location 2
          %5 = OpTypeFloat 32
          %6 = OpTypeVector %5 {width}
          %8 = OpTypePointer {storage} %6
          %9 = OpVariable %8 {storage}
"""


class StageTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.compiler = self.root / "slangc"
        self.compiler.write_bytes(b"compiler")
        self.invalid_dump = False
        self.validator_exit = 0

    def execute(self, command, cwd, stdout, **options):
        tool = Path(command[0]).name
        code = 0
        if len(command) == 2:
            stdout.write(b"version\n")
        elif tool == "slangc":
            if cwd.name != "spirv":
                stdout.write(b"failed to load downstream compiler")
                code = 1
            else:
                (cwd / command[-1]).write_bytes(b"\x03\x02#\x07" + bytes(16))
        elif tool == "spirv-val":
            code = self.validator_exit
        elif tool == "spirv-opt":
            (cwd / command[-1]).write_bytes((cwd / command[2]).read_bytes() + bytes(4))
        elif tool == "spirv-dis":
            name = command[-1].split(".")[0]
            if name == "mismatch" and self.invalid_dump:
                name = "matching"
            stdout.write(listing(name).encode())
        else:
            self.fail(command)
        return subprocess.CompletedProcess(command, code)

    def collect(self):
        with (patch.object(stages.shutil, "which", return_value=None),
              patch.object(subprocess, "run", self.execute)):
            return stages.collect(self.compiler, self.root)

    def test_collection(self):
        targets = self.collect()
        root = self.root / "stages"
        report = json.loads((root / "report.json").read_bytes())
        self.assertEqual(targets, report["targets"])
        self.assertEqual(stages.evidence.sha256(self.compiler), report["tools"]["slangc"]["sha256"])
        self.assertEqual("missing", targets["dxbc"]["status"])
        self.assertEqual("missing", targets["dxil"]["status"])
        self.assertEqual("passed", targets["spirv"]["status"])
        for name in ("vertex", "matching", "mismatch"):
            source = name + ".slang"
            self.assertEqual((stages.SOURCE / source).read_bytes(), (root / source).read_bytes())
            self.assertEqual(stages.evidence.sha256(root / source), report["sources"][source])
            fixture = targets["spirv"]["fixtures"][name]
            for record in (fixture, fixture["stripped"]):
                self.assertEqual("passed", record["status"])
                self.assertEqual("passed", record["validation"]["status"])
                self.assertTrue((root / "spirv" / record["disassembly"]["log"]).is_file())
                self.assertEqual(stages.evidence.sha256(root / "spirv" / record["output"]), record["sha256"])

    def test_one_incorrect_interface_fails_target(self):
        self.invalid_dump = True
        self.assertEqual("failed", self.collect()["spirv"]["status"])

    def test_validator_failure(self):
        self.validator_exit = 1
        self.assertEqual("failed", self.collect()["spirv"]["status"])

    def test_spirv_requires_entry_point_location_and_type_chain(self):
        for old, new in (("Location 2", "Location 1"), ("Output", "Input"), ("Vertex", "Fragment"),
                         ("OpTypeFloat 32", "OpTypeFloat 16"), ("OpVariable %8", "OpVariable %5")):
            with self.subTest(old=old):
                self.assertFalse(stages._spirv_interface(listing("vertex").replace(old, new), True, 2))

    def test_directx_signatures(self):
        fxc = "// Output signature:\n// TEXCOORD   2   xy   0   NONE   float   xy\nvs_5_0\n"
        dxc = '; Input signature:\n; TEXCOORD 2 xyz 0 NONE float xyz\ndefine void @main() {\n!"ps", i32 6, i32 0'
        self.assertTrue(stages._dx_interface(fxc, "dxbc", True, 2))
        self.assertTrue(stages._dx_interface(dxc, "dxil", False, 3))
        self.assertFalse(stages._dx_interface(dxc, "dxil", False, 2))
        self.assertFalse(stages._dx_interface(fxc.replace("Output", "Input"), "dxbc", True, 2))
        self.assertFalse(stages._dx_interface(fxc.replace("2", "1"), "dxbc", True, 2))
        self.assertFalse(stages._dx_interface(dxc.replace("ps", "vs"), "dxil", False, 3))
