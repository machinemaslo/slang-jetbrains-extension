import io
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from dev.renderdoc.replay_host import canonical_trace
from . import nvidia, providers, toolchains
from .backend import TARGETS
from .catalog import BACKENDS


class ToolchainTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.enterContext(patch.dict(os.environ, SLANG_VERIFY_CACHE=directory.name))
        self.enterContext(patch.object(toolchains, "host", return_value="linux-x86_64"))

    def test_cold_warm_and_changed_cache(self):
        def install(root):
            (root / "binary").write_bytes(b"original")

        with patch.object(toolchains, "install_slang", side_effect=install) as download:
            toolchains.provision("slang")
            toolchains.provision("slang")
            self.assertEqual(download.call_count, 1)
            root = toolchains.installed("slang")
            (root / "binary").write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "changed"):
                toolchains.provision("slang")
            self.assertEqual(download.call_count, 1)

    def test_corrupt_download_never_unpacked(self):
        filename = f"slang-{toolchains.SLANG['version']}-linux-x86_64.zip"
        (self.root / filename).write_bytes(b"bad")
        with patch.dict(os.environ, VCPKG_DOWNLOADS=str(self.root)), patch.object(toolchains, "unpack") as unpack:
            with self.assertRaisesRegex(ValueError, "SHA-256"):
                toolchains.provision("slang")
            unpack.assert_not_called()
        self.assertIsNone(toolchains.installed("slang"))

    @unittest.skipUnless(sys.platform == "linux", "Linux dynamic library lookup")
    def test_preview_worker_resolves_downstream_libraries_from_the_sdk(self):
        sdk = self.root / "slang"
        (sdk / "bin").mkdir(parents=True)
        (sdk / "lib").mkdir()
        library = sdk / "lib/libslang-compiler.so"
        library.touch()
        (sdk / "bin" / library.name).symlink_to("../lib/" + library.name)
        tools = {"slangc": str(sdk / "bin/slangc"), "lvp": "icd", "vkcube": "cube"}
        with patch.dict(os.environ, LD_LIBRARY_PATH="mesa"):
            _, env = providers.command(providers.SUITES["software-ide"], tools, self.root)
        self.assertEqual(env["LD_LIBRARY_PATH"].split(os.pathsep), [str(library.parent), "mesa"])

    def test_naga_hash_checked_before_running_cargo(self):
        with (patch.object(toolchains, "urlopen", return_value=io.BytesIO(b"bad")),
              patch.object(toolchains.subprocess, "run") as command):
            with self.assertRaisesRegex(ValueError, "Naga archive SHA-256"):
                toolchains.provision("naga")
            command.assert_not_called()

    def test_no_escape_from_sdk(self):
        path = self.root / "sdk.zip"
        with zipfile.ZipFile(path, "w") as bundle:
            bundle.writestr("../escape", b"bad")
        with self.assertRaisesRegex(ValueError, "unsafe"):
            toolchains.unpack(path, self.root / "stage")
        self.assertFalse((self.root / "escape").exists())

    def test_explicit_compiler_mismatch(self):
        with patch.dict(os.environ, SLANGC="other"), patch.object(toolchains, "version", return_value="old"):
            with self.assertRaisesRegex(ValueError, "requires Slang"):
                toolchains.resolve({"slangc": "other"}, {"slangc"})

    def test_default_skips_toolchains(self):
        with patch.object(toolchains, "installed", side_effect=AssertionError("unnecessary probe")):
            self.assertEqual(toolchains.resolve({}, set()), {})


class ProviderTest(unittest.TestCase):
    def test_backend_inventory(self):
        self.assertEqual(TARGETS.keys(), BACKENDS.keys())

    def test_github_pr_cannot_request_arbitrary_native_execution(self):
        with patch.dict(os.environ, GITHUB_ACTIONS="true", GITHUB_EVENT_NAME="pull_request"):
            for provider in ("local", "github"):
                with self.assertRaises(ValueError):
                    providers.prepare(["extended"], {}, provider)
            self.assertEqual(providers.prepare(["engine"], {}, "github"), {})

    @unittest.skipUnless(sys.platform == "linux", "Linux hosted checks")
    def test_only_complete_hosted_checks_can_run_before_merge(self):
        for event in ("pull_request", "merge_group"):
            with (patch.dict(os.environ, GITHUB_ACTIONS="true", GITHUB_EVENT_NAME=event,
                             RUNNER_ENVIRONMENT="github-hosted"),
                  patch.object(providers, "resolve", return_value={})):
                for check in ("software", "fixtures-x64-linux"):
                    names = providers.PRE_MERGE[check].suites
                    self.assertEqual(providers.prepare(names, {}, "github", check=check), {})
                    with self.assertRaises(ValueError):
                        providers.prepare(names, {}, "github")
                    with patch.dict(os.environ, RUNNER_ENVIRONMENT="self-hosted"):
                        with self.assertRaises(ValueError):
                            providers.prepare(names, {}, "github", check=check)
                for suite in ("backend.cuda", "capture", "native"):
                    with self.assertRaises(ValueError):
                        providers.prepare(["stability", suite], {}, "github", check="software")

    def test_capture_local_ids_preserve_aliases(self):
        trace = b"store\tResourceId::93/mip0\nsample\tResourceId::93/mip0\n"
        self.assertEqual(canonical_trace(trace), canonical_trace(trace.replace(b"93", b"95")))
        self.assertNotEqual(canonical_trace(trace), canonical_trace(trace.replace(b"93", b"95", 1)))
        self.assertNotEqual(canonical_trace(trace), canonical_trace(trace.replace(b"mip0", b"mip1")))

    def test_cuda_layout(self):
        def field(name, offset, size):
            return {"name": name, "binding": {"offset": offset, "size": size}}

        tile = {"fields": [field("scale", 0, 4), field("tint", 16, 16), field("weight", 32, 4)],
                "sizes": [{"kind": "uniform", "value": 48, "alignment": 16}]}
        params = [field("tiles", 0, 16), field("settings", 16, 8), field("material", 24, 8)]
        params[0]["type"] = {"resultType": tile}
        entry = {"name": "main", "stage": "compute", "threadGroupSize": [2, 1, 1]}
        reflection = {"entryPoints": [entry], "parameters": params}
        nvidia.check_layout(reflection)
        tile["sizes"][0]["value"] = 24
        with self.assertRaisesRegex(ValueError, "layout"):
            nvidia.check_layout(reflection)
