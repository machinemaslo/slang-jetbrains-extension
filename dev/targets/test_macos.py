"""Run with python3 -B -m unittest dev.targets.test_macos. No SDK required."""

import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import macos
else:
    import macos


def reflection():
    def record(size, *fields):
        return {"sizes": [{"kind": "uniform", "value": size}],
                "fields": [{"name": name, "binding": {"offset": offset, "size": width}}
                           for name, offset, width in fields]}

    def buffer(name, index, resource):
        return {"name": name, "binding": {"kind": "constantBuffer", "index": index}, "type": resource}

    return {
        "entryPoints": [{"name": "main", "stage": "compute", "threadGroupSize": [1, 1, 1]}],
        "parameters": [
            buffer("tiles", 0, {"kind": "resource", "baseShape": "structuredBuffer", "access": "readWrite",
                                "resultType": record(24, ("scale", 0, 4), ("tint", 4, 16), ("weight", 20, 4))}),
            buffer("settings", 1, {"kind": "constantBuffer",
                                   "elementType": record(8, ("scale", 0, 4), ("weight", 4, 4))}),
            buffer("material", 2, {"kind": "constantBuffer", "elementType": record(16, ("color", 0, 16))}),
        ],
    }


class MetalTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.source = Path(__file__).resolve().parents[1] / "playground/renderdoc/fill.comp.slang"
        self.reflection = reflection()
        self.controls = {"missing.metal": (255, "error[E38000]: no function found matching entry point name 'missingMetalEntry'"),
                         "invalid.air": (1, "error: invalidMetalLayout")}
        self.dispatch = (0, "Readback matched\n")
        self.clang = "ready"

    def execute(self, command, **options):
        code, stdout, stderr = 0, "", ""
        if "clang" in command and self.clang == ("missing" if "--find" in command else "broken"):
            code = 1
        elif "-o" in command:
            output = Path(command[command.index("-o") + 1])
            if output.name in self.controls:
                code, stderr = self.controls[output.name]
            elif output.name == "fill.metal":
                output.write_bytes(b"[[kernel]] void main_0() {}")
                path = Path(command[command.index("-reflection-json") + 1])
                path.write_text(json.dumps(self.reflection), encoding="utf-8")
            elif output.name == "fill.metallib":
                output.write_bytes(b"MTLB")
            else:
                output.write_bytes(b"artifact")
        elif Path(command[0]).name == "check-fill":
            if self.dispatch is None:
                raise subprocess.TimeoutExpired(command, options["timeout"])
            code, stdout = self.dispatch
        return subprocess.CompletedProcess(command, code, stdout, stderr)

    def probe(self, opt_in="1", common=None):
        with patch.object(macos.platform, "system", return_value="Darwin"), \
                patch.object(macos.shutil, "which", return_value="tool"), \
                patch.object(macos.subprocess, "run", side_effect=self.execute), \
                patch.dict(macos.os.environ, SLANG_METAL_RUN=opt_in):
            result = macos.probe(Path("slangc"), self.root, self.source, common=common)
        self.assertEqual(result, json.loads((self.root / "macos.json").read_text(encoding="utf-8")))
        self.assertFalse((self.root / result["directory"] / "check-fill").exists())
        return result

    def test_success(self):
        report = self.probe()
        for key in ("generation", "layout", "negative-entry", "negative-metal", "compile", "runtime"):
            self.assertEqual(report[key]["status"], "passed", key)
        self.assertEqual(report["layout"]["buffers"]["tiles"]["offsets"]["tint"], 4)
        self.assertEqual(report["sourceSha256"], report["sha256"]["fill.comp.slang"])
        self.assertIn("invalid.metal", report["sha256"])

    def test_fresh_common_library_has_distinct_readback_and_source_gate(self):
        common = self.root / "common"
        common.mkdir()
        msl = common / "fill.metal"
        msl.write_bytes(b"[[kernel]] void main_0() {}")
        report = self.probe(common=common)
        self.assertIn(str(msl), report["commands"]["compile"]["argv"])
        self.assertEqual(str(common / "fill.metallib"), report["commands"]["dispatch-library"]["argv"][-1])
        self.assertEqual("passed", report["library-runtime"]["status"])
        msl.write_bytes(b"[[kernel]] void main_1() {}")
        report = self.probe(common=common)
        self.assertEqual("failed", report["compile"]["status"])
        self.assertNotIn("dispatch-library", report["commands"])

    def test_requires_opt_in_and_trusted_source(self):
        report = self.probe("true")
        self.assertEqual(report["runtime"]["status"], "unavailable")
        self.assertNotIn("build-runner", report["commands"])
        self.source = self.root / "other.slang"
        self.source.write_bytes(b"other")
        report = self.probe()
        self.assertEqual(report["runtime"]["status"], "failed")
        self.assertNotIn("dispatch", report["commands"])

    def test_no_device_distinct_from_failure(self):
        for dispatch, status in [((77, ""), "unavailable"), ((1, ""), "failed"),
                                 ((0, "No Readback matched"), "failed"), (None, "failed")]:
            with self.subTest(dispatch=dispatch):
                self.dispatch = dispatch
                report = self.probe()
                self.assertEqual(report["compile"]["status"], "passed")
                self.assertEqual(report["runtime"]["status"], status)

    def test_clang_missing_or_broken(self):
        for clang, status in (("missing", "unavailable"), ("broken", "failed")):
            with self.subTest(clang=clang):
                self.clang = clang
                report = self.probe()
                self.assertEqual(report["runtime"]["status"], status)
                self.assertNotIn("dispatch", report["commands"])

    def test_layout_mismatch_blocks_dispatch(self):
        for change in ("slot", "offset", "stage", "missing"):
            self.reflection = reflection()
            params = self.reflection["parameters"]
            if change == "slot":
                params[2]["binding"]["index"] = 1
            elif change == "offset":
                params[0]["type"]["resultType"]["fields"][1]["binding"]["offset"] = 16
            elif change == "stage":
                self.reflection["entryPoints"][0]["stage"] = "vertex"
            else:
                params.pop()
            with self.subTest(change=change):
                report = self.probe()
                self.assertEqual(report["layout"]["status"], "failed")
                self.assertEqual(report["compile"]["status"], "failed")
                self.assertNotIn("dispatch", report["commands"])

    def test_controls_require_specific_rejection(self):
        for output, key in (("missing.metal", "negative-entry"), ("invalid.air", "negative-metal")):
            for failure in ((0, ""), (1, "error: missing SDK"), (-9, "")):
                with self.subTest(output=output, failure=failure), patch.dict(self.controls, {output: failure}):
                    report = self.probe()
                    self.assertEqual(report[key]["status"], "failed")
                    self.assertEqual(report["compile"]["status"], "failed")
                    self.assertNotIn("dispatch", report["commands"])
