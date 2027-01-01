import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

from . import nvidia, providers, toolchains
from .backend import TARGETS
from .registry import BACKENDS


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
    usage = "Current balance: 0.00 compute units\nUsage rate: 0.00/hr\nActive assignments: 1\n"

    def test_backend_inventory(self):
        self.assertEqual(TARGETS.keys(), BACKENDS.keys())

    def test_fail_closed_colab_preflight(self):
        providers.check_usage(self.usage, None)
        providers.check_usage("Enter the authorization code: " + self.usage, None)
        for text in ("", self.usage.replace("0.00", "0.01", 1), self.usage.replace("0.00/hr", "1.00/hr"),
                     "Unknown subscription\n" + self.usage,
                     self.usage.replace(": 1", ": 0"), self.usage.replace(": 1", ": 2")):
            with self.assertRaises(ValueError):
                providers.check_usage(text, None)
        providers.check_usage(self.usage.replace(": 1", ": 2"), "named")

    def test_github_pr_cannot_request_native_or_colab(self):
        with patch.dict(os.environ, GITHUB_ACTIONS="true", GITHUB_EVENT_NAME="pull_request"):
            for provider in ("local", "github", "colab"):
                with self.assertRaises(ValueError):
                    providers.prepare(["runtime.cuda"], {}, provider, execute=True)
            self.assertEqual(providers.prepare(["engine"], {}, "github"), {})

    def test_plan_never_authenticates(self):
        with (patch.dict(os.environ, {}, clear=True), patch.object(providers.sys, "platform", "linux"),
              patch.object(providers, "resolve", side_effect=lambda tools, _: tools),
              patch.object(subprocess, "run") as command):
            tools = {"colab": "colab", "slangc": "compiler", "ptxas": "assembler"}
            providers.prepare(["runtime.cuda"], tools, "colab")
            command.assert_not_called()
            command.return_value.stdout = self.usage
            providers.prepare(["runtime.cuda"], tools, "colab", execute=True)
            self.assertEqual(command.call_args.args[0], ["colab", "usage"])

    def test_cuda_response(self):
        identity = {"recipe": 4, "ptx": "known", "nonce": "new"}
        def reply(code=0, stdout="tile: 2 3 4 5 6 7\n"):
            return nvidia.PREFIX + json.dumps(dict(identity=identity, code=code, stdout=stdout, stderr=""))

        with self.assertRaises(ValueError):
            nvidia.verify(reply(), identity)
        self.assertEqual(nvidia.verify(reply(77), identity)["status"], "unavailable")
        with self.assertRaises(ValueError):
            nvidia.verify(reply(stdout="wrong"), identity)
        self.assertEqual(nvidia.verify(reply(1), identity)["status"], "failed")
        for text in ("", reply().replace("new", "old"), reply() + "\n" + reply(), reply(False)):
            with self.assertRaises(ValueError):
                nvidia.verify(text, identity)

    def test_colab_exec_only_uses_existing_session(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)
            identity = {"recipe": 4, "nonce": "test"}
            text = nvidia.PREFIX + json.dumps(dict(identity=identity, code=77, stdout="no driver", stderr=""))
            with (patch.object(nvidia, "payload", return_value=("reviewed payload", identity)),
                  patch.object(nvidia.sys, "argv", ["nvidia", directory, "--colab", "colab", "--session", "gpu"]),
                  patch.object(subprocess, "run") as command):
                command.return_value.stdout = text
                self.assertEqual(nvidia.main(), 77)
                self.assertEqual(command.call_count, 1)
                self.assertEqual(command.call_args.args[0], ["colab", "exec", "--timeout", "120", "-s", "gpu"])
                self.assertEqual(command.call_args.kwargs["input"], "reviewed payload")
            self.assertEqual(json.loads((output / "result.json").read_text())["code"], 77)
