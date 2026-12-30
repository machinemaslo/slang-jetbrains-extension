import os
from pathlib import Path
import shutil
import signal
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

from dev.targets import sdk_worker as sdk


class ProtocolTest(unittest.TestCase):
    def test_rejects_extra_or_oversized_output(self):
        for data in (b"one\ntwo\n", b"x" * sdk.REPLY_LIMIT + b"\n"):
            with tempfile.TemporaryFile() as stream:
                stream.write(data)
                stream.seek(0)
                with self.assertRaises(ValueError):
                    sdk.reply(stream, 1, time.monotonic() + 1)


COMPILER = Path(sdk.COMPILER).absolute()


@unittest.skipUnless(sys.platform == "linux" and COMPILER.is_file() and shutil.which("clang++")
                     and shutil.which("prlimit"), "requires Linux, vcpkg Slang SDK, clang++ and prlimit")
class WorkerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        root = Path(temp.name)
        cls.exe = root / "probe"
        sdk.build_probe(COMPILER, cls.exe)
        cls.original, cls.edit, cls.offset = [path.read_bytes() for path in sdk.revisions(root)]
        cls.baselines = {source: sdk.cli(COMPILER, source, "sh")
                         for source in (cls.original, cls.edit, cls.offset)}

    def setUp(self):
        self.worker = sdk.Worker(COMPILER, self.exe)
        self.addCleanup(self.worker.close)

    def compare(self, source, order="sh", backend="sdk", **options):
        result = self.worker.request(source, order, **options)
        self.assertEqual(backend, result["backend"], result)
        for key in ("layouts", "artifacts"):
            expected = self.baselines[source][key]
            self.assertEqual({sdk.TARGETS[k][0]: expected[sdk.TARGETS[k][0]] for k in order}, result[key])
        return result

    def test_edits_revert_and_target_changes_in_one_process(self):
        first = self.compare(self.original)
        second = self.compare(self.edit, "hs")
        self.assertNotEqual(first["layouts"], second["layouts"])
        offset = self.compare(self.offset, "s")
        self.assertNotEqual(first["artifacts"]["spirv"], offset["artifacts"]["spirv"])
        self.compare(self.edit, "h")
        last = self.compare(self.original)
        self.assertEqual((first["pid"], 4), (last["pid"], last["index"]))
        self.assertGreater(last["residentKiB"], 0)

    def test_crash_then_restart(self):
        self.compare(self.original)
        process = self.worker.process
        process.kill()
        process.wait()
        self.compare(self.edit, "hs", "cli")
        self.assertEqual(0, self.compare(self.original)["index"])

    def test_timeout_reaps_worker_before_retry(self):
        self.compare(self.original)
        process = self.worker.process
        process.send_signal(signal.SIGSTOP)
        os.waitpid(process.pid, os.WUNTRACED)
        result = self.compare(self.edit, backend="cli", timeout=0.05)
        self.assertEqual("TimeoutError", result["fallback"])
        self.assertEqual(-signal.SIGKILL, process.returncode)

    def test_recycle_after_count_or_rss_limit(self):
        with patch.object(sdk, "MAX_REQUESTS", 2):
            self.compare(self.original)
            self.compare(self.edit)
            self.assertIsNone(self.worker.process)
        with patch.object(sdk, "RSS_LIMIT_KIB", 1):
            self.assertEqual(0, self.compare(self.original)["index"])
            self.assertIsNone(self.worker.process)

    def test_invalid_requests_never_compile(self):
        for source, order in ((b"", "s"), (b"\0", "h"), (b"a" * (sdk.SOURCE_LIMIT + 1), "sh"),
                              (self.original, "ss"), (self.original, "s\nh")):
            with self.assertRaises(ValueError):
                self.worker.request(source, order)
        self.assertIsNone(self.worker.process)

    def test_failed_revision_cannot_return_previous_results(self):
        self.compare(self.original)
        with self.assertRaisesRegex(RuntimeError, "slangc"):
            self.worker.request(b"struct {")
        self.assertEqual(0, self.compare(self.edit)["index"])
