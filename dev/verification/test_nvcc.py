import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from dev.targets import run
from . import toolchains


class NvccTest(unittest.TestCase):
    def test_unverified_archive_is_never_extracted(self):
        with (tempfile.TemporaryDirectory() as temp,
              patch.object(toolchains, "urlopen", return_value=io.BytesIO(b"bad")),
              patch.object(toolchains.tarfile, "open") as unpack):
            with self.assertRaisesRegex(ValueError, "cuda_nvcc archive SHA-256"):
                toolchains.install_nvcc(Path(temp) / "stage", Path(temp) / "runtime")
            unpack.assert_not_called()

    def test_managed_paths_keep_wheel_assembler_first(self):
        with (tempfile.TemporaryDirectory() as temp,
              patch.object(toolchains, "host", return_value="linux-x86_64"),
              patch.object(toolchains, "installed", return_value=Path(temp))):
            root = Path(temp)
            pkg = root / "lib/python3.12/site-packages/nvidia"
            assembler = pkg / "cuda_nvcc/bin/ptxas"
            assembler.parent.mkdir(parents=True)
            assembler.touch()
            for required in ({"ptxas"}, {"nvcc"}):
                tools = toolchains.resolve({"nvcc": "external"}, required)
                env = toolchains.environment(tools)
                self.assertEqual(str(root / "cuda_nvcc/bin/nvcc"), tools["nvcc"])
                self.assertEqual(str(assembler), tools["ptxas"])
                self.assertEqual([str(assembler.parent), str(root / "cuda_nvcc/bin")],
                                 env["PATH"].split(os.pathsep)[:2])
                self.assertEqual(str(pkg / "cuda_runtime"), env["CUDA_PATH"])
                self.assertEqual(str(pkg / "cuda_nvrtc/lib"), env["LD_LIBRARY_PATH"].split(os.pathsep)[0])

    def test_extended_requires_each_independent_producer(self):
        checks = {"cuda": {"status": "passed", "input": "common/fill.cu"},
                  "nvrtc": {"status": "passed"},
                  "ptx": {"status": "passed", "input": "common/fill.ptx"}}
        targets = {name: {"artifact": {"status": "passed"}} for name in ("cuda", "cuh", "ptx")}
        common = {"targets": targets, "backendProbes": {"cuda": {"checks": checks}}}
        run.require_cuda(common)
        for name, tool in (("cuda", "NVCC"), ("nvrtc", "NVRTC"), ("ptx", "ptxas")):
            with patch.dict(checks[name], status="unavailable"), self.assertRaisesRegex(ValueError, tool):
                run.require_cuda(common)
        with patch.dict(checks["ptx"], input="cuda/nvcc.ptx"), self.assertRaisesRegex(ValueError, "ptxas"):
            run.require_cuda(common)
        with patch.dict(checks["cuda"], input="other.cu"), self.assertRaisesRegex(ValueError, "NVCC"):
            run.require_cuda(common)
        with self.assertRaisesRegex(ValueError, "NVCC"):
            run.check_required({"platform": "linux", "probes": {"common": {"targets": targets}}}, extended=True)
