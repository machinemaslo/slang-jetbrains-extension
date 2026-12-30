import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from dev.targets import specialized


def container():
    def chunk(tag, body):
        return tag + len(body).to_bytes(4, "little") + body

    def aligned(parts):
        data = b""
        for part in parts:
            data += bytes(-len(data) % 8) + part
        return data

    fossil = b"\xabfossil 100\xbb\r\n\x1a\n\x14\0\0\0"
    riff = chunk(b"RIFF", aligned([
        b"smod", chunk(b"name", b"kernels"), chunk(b"SHA1", bytes(20)),
        chunk(b"LIST", b"fdep"),
        *(chunk(b"LIST", aligned([tag, chunk(tag, fossil)])) for tag in (b"ir  ", b"ast ")),
    ]))
    return (b"SVMC\x64\0\0\0" + chunk(b"SVFN", bytes(4))
            + chunk(b"SVKN", riff) + b"SVCS" + bytes(8))


class SpecializedTest(unittest.TestCase):
    def test_vm_rejects_every_truncation_and_suffix(self):
        data = container()
        specialized.check_vm(data)
        for size in range(len(data)):
            with self.subTest(size=size), self.assertRaises(ValueError):
                specialized.check_vm(data[:size])
        with self.assertRaises(ValueError):
            specialized.check_vm(data + b"\0")

    def test_vm_nested_lengths_and_types(self):
        data = container()
        for marker in (b"SVKN", b"RIFF", b"name", b"LIST", b"ir  ", b"ast ", b"fossil 100"):
            with self.subTest(marker=marker), self.assertRaises(ValueError):
                specialized.check_vm(data.replace(marker, bytes(len(marker)), 1))
        for marker in (b"RIFF", b"SHA1", b"ir  ", b"ast ", b"\r\n\x1a\n"):
            start = data.rindex(marker) + len(marker)
            with self.subTest(marker=marker), self.assertRaises(ValueError):
                specialized.check_vm(data[:start] + b"\xff" * 4 + data[start + 4:])

    @patch.object(specialized, "invoke", return_value=({"status": "passed"}, "2026.23"))
    def test_pin_and_output_reuse(self, invoke):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaisesRegex(ValueError, "expected Slang"):
                specialized.collect(Path("slangc"), Path(tmp))
            with self.assertRaisesRegex(ValueError, "empty"):
                specialized.collect(Path("slangc"), Path(tmp))
            invoke.assert_called_once()

    @patch.object(specialized, "invoke")
    def test_negative_control_requires_specific_diagnostic_and_exit(self, invoke):
        def fake(directory, key, *args):
            if key == "hpp":
                (directory / "interface.hpp").write_bytes(b"#pragma once\n")
            if key == "hpp-wrong":
                return {"status": "failed", "exitCode": code}, diagnostic
            return {"status": "passed"}, specialized.VERSION

        invoke.side_effect = fake
        message = "error: static assertion failed: unexpected count offset"
        for code, diagnostic, expected in (
            (0, message, "failed"), (-11, message, "failed"), (1, "error: syntax\nunexpected count offset", "failed"),
            (1, message, "passed"),
        ):
            with self.subTest(code=code), tempfile.TemporaryDirectory() as tmp:
                result = specialized.collect(Path("slangc"), Path(tmp))
                self.assertEqual(result["hpp"]["status"], expected)
                self.assertEqual(result["slangvm"]["status"], "failed")
