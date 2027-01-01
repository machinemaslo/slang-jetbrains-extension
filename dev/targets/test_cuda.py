import ctypes
import os
from pathlib import Path
import runpy
import struct
import tempfile
import unittest
from unittest.mock import Mock, patch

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
        self.runtime = (0, "tile: 2 3 4 5 6 7")
        self.cubin = ELF

    def invoke(self, directory, key, *args):
        if key == "dispatch":
            code, log = self.runtime
        elif key.endswith("-negative"):
            self.assertIn(b"INVALID", (directory / args[-3]).read_bytes().upper())
            code, log = self.negative
        else:
            (directory / args[-1]).write_bytes(PTX if key == "nvcc" else self.cubin)
            code, log = 0, ""
        return {"exitCode": code, "status": "passed" if code == 0 else "failed"}, log

    def probe(self, tools=("nvcc", "ptxas"), enabled=True):
        with (patch.object(cuda, "invoke", self.invoke),
              patch.object(cuda.shutil, "which", lambda tool: tool if tool in tools else None),
              patch.dict(os.environ, SLANG_CUDA_RUN="1" if enabled else "0")):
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

    def test_both_controls_and_readback(self):
        result = self.probe()
        self.assertEqual("passed", result["validation"]["status"])
        self.assertEqual("passed", result["runtime"]["status"])
        self.assertEqual("common/fill.ptx", result["runtime"]["input"])
        self.assertEqual({"nvcc", "nvcc-negative", "ptxas", "ptxas-negative", "dispatch"},
                         result["commands"].keys())

    def test_nvrtc_missing(self):
        self.ptx.unlink()
        result = self.probe(enabled=False)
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

    def test_no_device(self):
        self.runtime = (77, "No CUDA devices")
        result = self.probe(("ptxas",))
        self.assertEqual("passed", result["validation"]["status"])
        self.assertEqual("unavailable", result["runtime"]["status"])

    def test_wrong_readback(self):
        self.runtime = (0, "tile: 0 0 0 0 0 0")
        self.assertEqual("failed", self.probe()["runtime"]["status"])

    def test_driver_layout_and_mismatch(self):
        readback = runpy.run_path(str(Path(cuda.__file__).with_name("cuda") / "readback.py"))["readback"]
        driver = Mock()
        for name in ("cuDeviceGet", "cuDevicePrimaryCtxRetain", "cuCtxSetCurrent", "cuModuleLoadData",
                     "cuModuleGetFunction", "cuMemcpyHtoD_v2", "cuLaunchKernel", "cuCtxSynchronize",
                     "cuDevicePrimaryCtxRelease_v2"):
            getattr(driver, name).return_value = 0

        def address(pointer, value):
            ctypes.cast(pointer, ctypes.POINTER(ctypes.c_uint64))[0] = value
            return 0

        driver.cuModuleGetGlobal_v2.side_effect = lambda _, size, *args: address(size, 32)
        driver.cuMemAlloc_v2.side_effect = lambda ptr, size: address(ptr, size.value)
        tile = struct.pack("<f12x4ff12x", 2, 3, 4, 5, 6, 7)
        driver.cuMemcpyDtoH_v2.side_effect = lambda dst, *_: ctypes.memmove(dst, tile, 48) and 0
        readback(driver, PTX)
        self.assertEqual(struct.pack("<4Q", 48, 1, 8, 16), driver.cuMemcpyHtoD_v2.call_args.args[1])
        tile = bytes(48)
        with self.assertRaisesRegex(ValueError, "Incorrect tile"):
            readback(driver, PTX)
        self.assertEqual(2, driver.cuDevicePrimaryCtxRelease_v2.call_count)
