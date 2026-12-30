"""Probe classification checks; set WGSL_SLANGC to enable the real GPU test."""

import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import wgsl
else:
    import wgsl


class WgslTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.source = self.root / "fill.comp.slang"

    def collect(self, code=0, log="WGSL validation passed", data=None, compile_code=0):
        def execute(command, cwd, stdout, timeout, **options):
            self.assertLessEqual(timeout, 90)
            if command[-1] == "sequence.wgsl":
                if not compile_code:
                    (cwd / command[-1]).write_text("shader", encoding="utf-8")
                return subprocess.CompletedProcess(command, compile_code)
            self.assertEqual(Path(command[-1]), wgsl.FIXTURES / "worker.py")
            self.assertTrue((cwd / "invalid.wgsl").is_file())
            stdout.write(log.encode())
            if data is not None:
                (cwd / "readback.bin").write_bytes(data)
            return subprocess.CompletedProcess(command, code)

        with patch("subprocess.run", side_effect=execute):
            return wgsl.probe(Path("slangc"), self.root, self.source)

    def test_compile_failure_stops_before_worker(self):
        report = self.collect(compile_code=1)
        self.assertNotIn("worker", report)
        self.assertEqual(report["validation"]["status"], "failed")
        self.assertEqual(report["runtime"]["status"], "unavailable")

    def test_missing_adapter(self):
        report = self.collect(77, "WebGPU unavailable: no adapter")
        for phase in ("validation", "runtime"):
            self.assertEqual(report[phase]["status"], "unavailable")
            self.assertIn("no adapter", report[phase]["reason"])

    def test_negative_control_accepted(self):
        report = self.collect(1, "wgpu accepted invalid.wgsl")
        self.assertEqual(report["validation"]["status"], "failed")
        self.assertEqual(report["runtime"]["status"], "unavailable")

    def test_execution_failure_preserves_validation(self):
        report = self.collect(1, data=struct.pack("<4I", 7, 10, 13, 16))
        self.assertEqual(report["validation"]["status"], "passed")
        self.assertEqual(report["runtime"]["status"], "failed")

    def test_wrong_size(self):
        self.assertEqual(self.collect(data=bytes(15))["runtime"]["status"], "failed")

    def test_wrong_values(self):
        runtime = self.collect(data=bytes(16))["runtime"]
        self.assertEqual(runtime["status"], "failed")
        self.assertEqual(runtime["actual"], [0] * 4)

    def test_readback(self):
        report = self.collect(data=struct.pack("<4I", 7, 10, 13, 16))
        self.assertEqual(report["validation"]["status"], "passed")
        self.assertEqual(report["runtime"]["status"], "passed")

    @unittest.skipUnless(os.environ.get("WGSL_SLANGC"), "requires slangc, wgpu and an adapter")
    def test_real_compute(self):
        report = wgsl.probe(Path(os.environ["WGSL_SLANGC"]), self.root, self.source)
        self.assertEqual(report["validation"]["status"], "passed", report)
        self.assertEqual(report["runtime"]["status"], "passed", report)
        self.assertEqual(report["runtime"]["actual"], [7, 10, 13, 16])
