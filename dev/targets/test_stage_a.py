import subprocess
import unittest
from pathlib import Path
from unittest.mock import patch

from dev.targets import sdk_probe, upstream


class StageATest(unittest.TestCase):
    def test_golden_rejects_failed_or_ambiguous_output(self):
        envelope = b"result code = 0\nstandard error = {\n}\nstandard output = {\n%s\n}\n"
        self.assertEqual({}, upstream.golden(envelope % b"{}"))
        for output in (envelope.replace(b"= 0", b"= 1") % b"{}", envelope % b'{"x":1,"x":2}'):
            with self.assertRaises(ValueError):
                upstream.golden(output)

    @patch("dev.targets.upstream.subprocess.check_output", return_value=upstream.REVISION)
    @patch("dev.targets.upstream.subprocess.run")
    def test_native_summary_cannot_hide_ignored_or_duplicate_reflection(self, run, _head):
        passed = "passed test: 'tests/reflection/example.slang'\n"
        for output in ("100% of tests passed", passed * 2, passed.replace("passed", "ignored")):
            run.return_value = subprocess.CompletedProcess([], 0, output)
            with self.assertRaisesRegex(ValueError, "unexpected slang-test"):
                upstream.native_tests(Path("."), Path("runner"), ["example.slang"])

    @patch("dev.targets.sdk_probe.run")
    @patch("dev.targets.sdk_probe.spirv_layout")
    def test_explicit_offset_requires_independent_artifact(self, layout, _run):
        reflection = 48, (0, 16, 32)
        layout.return_value = reflection
        with self.assertRaisesRegex(AssertionError, "wrong decorated offset"):
            sdk_probe.check_artifact(Path("sample"), "spirv", "offset", reflection, None)
        layout.return_value = sdk_probe.OFFSET_LAYOUT
        sdk_probe.check_artifact(Path("sample"), "spirv", "offset", reflection, None)
        with self.assertRaisesRegex(AssertionError, "differs from reflection"):
            sdk_probe.check_artifact(Path("sample"), "spirv", "original", reflection, None)
