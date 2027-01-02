import os
from pathlib import Path
import shutil
import signal
import sys
import tempfile
import unittest
from unittest.mock import patch

from . import sdk_worker as sdk


COMPILER = Path(sdk.COMPILER).absolute()


@unittest.skipUnless(sys.platform == "linux" and COMPILER.is_file() and shutil.which("clang++")
                     and shutil.which("prlimit"), "requires Linux, vcpkg Slang SDK, clang++ and prlimit")
class RecoveryTest(unittest.TestCase):
    def test_worker_dies_with_request_pending(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            exe = root / "probe"
            sdk.build_probe(COMPILER, exe)
            original, edit, offset = [path.read_bytes() for path in sdk.revisions(root)]
            with sdk.Worker(COMPILER, exe) as worker:
                self.assertEqual("sdk", worker.request(original)["backend"])
                process = worker.process
                directory = worker.root
                read_reply = sdk.reply

                # Stop before submission so the child cannot win the race to reply.
                process.send_signal(signal.SIGSTOP)
                os.waitpid(process.pid, os.WUNTRACED)

                def crash_after_write(pipe, count, deadline):
                    process.kill()
                    return read_reply(pipe, count, deadline)

                with patch.object(sdk, "reply", crash_after_write):
                    retry = worker.request(edit, "hs")
                self.assertEqual(-signal.SIGKILL, process.returncode)
                self.assertIsNone(worker.process)
                self.assertFalse(directory.exists())
                self.assertEqual("EOFError", retry.pop("fallback"))
                retry.pop("wallMs")
                self.assertEqual(sdk.cli(COMPILER, edit, "hs"), retry)

                restarted = worker.request(offset)
                self.assertEqual("sdk", restarted["backend"])
                self.assertEqual(0, restarted["index"])
                expected = sdk.cli(COMPILER, offset, "sh")
                for key in ("layouts", "artifacts"):
                    self.assertEqual(expected[key], restarted[key])
