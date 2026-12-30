"""Linux CPU collection checks, including the installed toolchain when present."""

import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import cpu, run
else:
    import cpu
    import run


SOURCE = cpu.evidence.SOURCE
SLANGC = Path(os.environ.get("SLANGC", SOURCE.parents[3] / "vcpkg_installed/x64-linux/tools/shader-slang/slangc"))


@unittest.skipUnless(sys.platform == "linux", "Linux CPU collection")
class CpuTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.common = self.root / "common"
        self.common.mkdir()
        shutil.copyfile(SOURCE, self.common / SOURCE.name)

    def test_bundle_and_foreign_source_are_rejected_before_commands(self):
        with patch.object(cpu, "invoke") as invoke:
            for source in (self.common / SOURCE.name, SOURCE):
                if source == SOURCE:
                    (self.root / "manifest.json").write_text("{}")
                result = cpu.probe(SLANGC, self.root, source)
                self.assertEqual("failed", result["validation"]["status"])
                self.assertEqual("unavailable", result["runtime"]["status"])
            invoke.assert_not_called()

    def test_missing_tools(self):
        (self.common / "fill.ll").write_text("define void @main_Group() { ret void }")
        with patch.dict(os.environ, PATH=str(self.root)):
            result = cpu.probe(self.root / "missing", self.root, SOURCE)
        for phase in ("abi", "llvm", "validation", "runtime"):
            self.assertEqual("unavailable", result[phase]["status"])
            self.assertTrue(result[phase]["reason"])

    def test_negative_requires_specific_diagnostic_and_normal_exit(self):
        for code, text in ((0, "expected"), (-11, "expected"), (1, "other")):
            with patch.object(cpu, "invoke", return_value=({"status": "failed", "exitCode": code}, text)):
                result = cpu.check(self.root, {}, "negative", "tool", rejection="expected")
                self.assertEqual("failed", result["status"])

    def test_incorrect_readback_despite_success_exit(self):
        (self.root / "dispatch.log").write_text("2 -1 3 4 5 0\n")
        with patch.object(cpu, "check", return_value={"status": "passed"}):
            self.assertEqual("failed", cpu.dispatch(self.root, {})["status"])

    @unittest.skipUnless(SLANGC.is_file(), "requires Slang")
    def test_changed_common_cpp_never_built(self):
        (self.common / "fill.cpp").write_text("#error foreign code")
        result = cpu.probe(SLANGC, self.root, SOURCE)
        self.assertIn("differs", result["abi"]["reason"])
        self.assertNotIn("build", result["commands"])
        self.assertNotIn("dispatch", result["commands"])

    @unittest.skipUnless(SLANGC.is_file() and shutil.which("clang++") and shutil.which("opt"),
                         "requires Slang, clang++ and opt")
    def test_native_fill(self):
        for target in ("cpp", "llvm-shader-ir"):
            artifact = run.compile_target(self.common, SLANGC.absolute(), target, False)
            self.assertEqual("passed", artifact["status"], artifact)
        result = run.collect_probe("cpu", SLANGC, self.root)
        for phase in ("abi", "llvm", "validation", "runtime"):
            self.assertEqual("passed", result[phase]["status"], result[phase])
        for name in ("invalid-abi", "invalid-ir", "empty-dispatch"):
            self.assertEqual(1, result["commands"][name]["exitCode"])
        self.assertFalse((self.root / "cpu/check-fill").exists())
        self.assertEqual("2 -1 3 4 5 0.5\n", (self.root / "cpu/dispatch.log").read_text())
