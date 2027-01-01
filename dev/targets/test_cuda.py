import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import cuda
else:
    import cuda


PTX = b""".version 8.0
.target sm_80
.address_size 64
.visible .const .align 8 .b8 SLANG_globalParams[32];
.visible .entry main_0() { ret; }
"""
ELF = b"\x7fELF\x02\x01" + bytes(12) + b"\xbe\x00" + bytes(44)


class CudaTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.source = self.root / "fill.comp.slang"
        self.source.write_text("fixture")
        self.common = self.root / "common"
        self.common.mkdir()
        (self.common / self.source.name).write_text("fixture")
        (self.common / "fill.cu").write_text("kernel")
        self.ptx = self.common / "fill.ptx"
        self.ptx.write_bytes(PTX)
        self.negative = (1, "error: SLANG_INVALID_CUDA invalid_slang_ptx")
        self.cubin = ELF

    def invoke(self, directory, key, *args):
        if key.endswith("-negative"):
            self.assertIn(b"INVALID", (directory / args[-3]).read_bytes().upper())
            code, log = self.negative
        else:
            (directory / args[-1]).write_bytes(PTX if key == "nvcc" else self.cubin)
            code, log = 0, ""
        return {"exitCode": code, "status": "passed" if code == 0 else "failed"}, log

    def probe(self, tools=("nvcc", "ptxas")):
        with (patch.object(cuda, "invoke", self.invoke),
              patch.object(cuda.shutil, "which", lambda tool: tool if tool in tools else None),
              patch.dict(os.environ, SLANG_CUDA_RUN="1")):
            return cuda.probe(Path("slangc"), self.root, self.source)

    def test_no_toolchain(self):
        result = self.probe(())
        for key in ("validation", "runtime"):
            self.assertEqual("unavailable", result[key]["status"])
            self.assertTrue(result[key]["reason"])
        self.assertFalse(result["commands"])

    def test_nvrtc_requires_both_consumers_and_negative_controls(self):
        (self.common / "fill.cuh").write_text("header")
        directory = self.root / "cuda"
        directory.mkdir()
        (directory / "cu.ptx").write_bytes(PTX)
        header = directory / "cuh.ptx"
        header.write_bytes(PTX.replace(b"main_0", b"checkHeader"))
        log = "\n".join(f"fill.{suffix} compiled and rejected invalid stride" for suffix in ("cu", "cuh"))
        success = {"status": "passed", "exitCode": 0}
        with patch.object(cuda, "invoke", return_value=(success, log)) as execute:
            self.assertEqual("passed", cuda.compile_outputs(directory, {})["status"])
            execute.return_value = success, log.splitlines()[0]
            with self.assertRaisesRegex(ValueError, "control for cuh"):
                cuda.compile_outputs(directory, {})
            execute.return_value = success, log
            header.write_bytes(PTX)
            with self.assertRaisesRegex(ValueError, "header consumer"):
                cuda.compile_outputs(directory, {})
            execute.return_value = {"status": "failed", "exitCode": -11}, "crash"
            self.assertEqual("failed", cuda.compile_outputs(directory, {})["status"])

    def test_both_controls_without_dispatch_even_with_legacy_opt_in(self):
        result = self.probe()
        self.assertEqual("passed", result["validation"]["status"])
        self.assertEqual("unavailable", result["runtime"]["status"])
        self.assertEqual("common/fill.ptx", result["checks"]["ptx"]["input"])
        self.assertEqual({"nvcc", "nvcc-negative", "ptxas", "ptxas-negative"},
                         result["commands"].keys())

    def test_nvrtc_missing(self):
        self.ptx.unlink()
        result = self.probe()
        self.assertEqual("cuda/nvcc.ptx", result["checks"]["ptx"]["input"])
        self.assertEqual("passed", result["validation"]["status"])
        self.assertNotIn("dispatch", result["commands"])

    def test_nvrtc_terminator_does_not_hide_the_negative_control(self):
        self.ptx.write_bytes(PTX + b"\0")
        result = self.probe(("ptxas",))
        self.assertEqual("passed", result["validation"]["status"])
        negative = (self.root / "cuda/ptxas-negative.ptx").read_bytes()
        self.assertIn(b"invalid_slang_ptx", negative.split(b"\0")[0])

    def test_truncated_ptx_is_not_dispatched(self):
        self.ptx.write_bytes(PTX + b"\0more")
        result = self.probe(("ptxas",))
        self.assertEqual("failed", result["validation"]["status"])
        self.assertFalse(result["commands"])

    def test_false_positive_compiler(self):
        self.negative = (0, "")
        result = self.probe()
        self.assertEqual("failed", result["validation"]["status"])
        self.assertNotIn("dispatch", result["commands"])

    def test_crash_is_not_rejection(self):
        self.negative = (-11, "invalid_slang_ptx")
        self.assertEqual("failed", self.probe(("ptxas",))["validation"]["status"])

    def test_invalid_cubin(self):
        self.cubin = b"not an ELF"
        self.assertEqual("failed", self.probe()["validation"]["status"])

    def test_incompatible_ptx_blocks_launch(self):
        self.ptx.write_bytes(PTX.replace(b"[32]", b"[24]"))
        result = self.probe()
        self.assertEqual("failed", result["validation"]["status"])
        self.assertNotIn("dispatch", result["commands"])

    def test_nvcc_requires_specific_rejection(self):
        self.negative = (1, "unrelated failure")
        result = self.probe(("nvcc",))
        self.assertEqual("failed", result["checks"]["cuda"]["status"])

    def test_half_prelude_enabled_for_both_nvcc_commands(self):
        (self.common / "fill.cu").write_text("__half value;")
        with patch.object(cuda, "invoke", side_effect=self.invoke) as invoke:
            check = cuda.validate(self.root, {}, "cuda", self.common / "fill.cu", "nvcc")
        self.assertEqual("passed", check["status"])
        for call in invoke.call_args_list:
            self.assertIn("-DSLANG_CUDA_ENABLE_HALF", call.args)
