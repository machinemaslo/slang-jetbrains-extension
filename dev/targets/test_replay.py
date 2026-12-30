"""Local evidence tests: python3 -B -m unittest dev.targets.test_replay"""

import copy
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import replay
else:
    import replay


def digest(data):
    return hashlib.sha256(data).hexdigest()


class ReplayTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.run_dir = self.root / "baseline"
        self.fixture = "artifacts/fill.spv"
        self.data = b"\x03\x02#\x07\x00\xff"
        self.files = {self.fixture: self.data, "probe.py": b"raise RuntimeError('untrusted')"}
        self.report = {
            "schemaVersion": 1, "platform": "win32", "compilerVersion": "2026.22",
            "sourceSha256": digest(replay.SOURCE.read_bytes()),
            "probes": {
                "common": {"platform": "win32", "compiler": {"version": "2026.22"},
                           "targets": {"spirv": {"validation": {"status": "passed"}}}},
                "windows": {"status": "passed", "command": ["python", "probe.py"]},
            },
        }
        self.files["common/version.log"] = b"2026.22\n"
        self.files[f"common/{replay.SOURCE.name}"] = replay.SOURCE.read_bytes()
        self.add_records(self.report)
        self.write_run(self.run_dir, self.report)

    def add_records(self, report):
        for name, result in report["probes"].items():
            self.files[f"{name}.json"] = json.dumps(result).encode()
        report["artifacts"] = [{"path": key, "sha256": digest(value)} for key, value in self.files.items()]

    def write_run(self, root, report):
        for name, data in self.files.items():
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        (root / "manifest.json").write_text(json.dumps(report), encoding="utf-8")

    def cli(self, *args):
        return subprocess.run([sys.executable, "-IB", replay.__file__, self.run_dir, *args],
                              capture_output=True, timeout=10)

    def test_foreign_evidence_and_binary_fixture(self):
        self.assertEqual(replay.verify(self.run_dir), self.report)
        self.assertEqual(json.loads(self.cli().stdout), self.report)
        result = self.cli("--fixture", self.fixture)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, self.data)
        for path in ("../outside", "manifest.json", "absent"):
            with self.assertRaises(ValueError):
                replay.read_fixture(self.run_dir, path)

    def test_no_partial_access_after_tampering(self):
        (self.run_dir / "probe.py").write_bytes(b"changed")
        result = self.cli("--fixture", self.fixture)
        self.assertEqual(result.returncode, 2)
        self.assertIn(b"sha256 mismatch", result.stderr)
        self.assertEqual(result.stdout, b"")

    def test_exact_inventory(self):
        extra = self.run_dir / ".hidden"
        extra.touch()
        with self.assertRaisesRegex(ValueError, "unlisted"):
            replay.verify(self.run_dir)
        extra.unlink()
        (self.run_dir / self.fixture).unlink()
        with self.assertRaisesRegex(ValueError, "missing artifact"):
            replay.verify(self.run_dir)
        (self.run_dir / "manifest.json").unlink()
        with self.assertRaisesRegex(ValueError, "missing manifest"):
            replay.verify(self.run_dir)

    def test_schema_and_freshness(self):
        for key, value in (("schemaVersion", True), ("schemaVersion", 2), ("schemaVersion", 1.0),
                           ("platform", " "), ("compilerVersion", None), ("sourceSha256", "0" * 64),
                           ("probes", []), ("probes", {"": {}}), ("artifacts", {}),
                           ("artifacts", [None]), ("artifacts", [{"path": "probe.py", "sha256": 0}]),
                           ("artifacts", self.report["artifacts"] * 2)):
            with self.subTest(key=key, value=value), self.assertRaises(ValueError):
                self.write_run(self.run_dir, {**self.report, key: value})
                replay.verify(self.run_dir)

    def test_malformed_manifest(self):
        data = json.dumps(self.report).encode()
        for raw in (b"\xff", b"{", b"[]", b'{"schemaVersion":1,' + data[1:],
                    data.replace(b'"passed"', b"NaN"), data.replace(b'"passed"', b"1e999")):
            (self.run_dir / "manifest.json").write_bytes(raw)
            with self.assertRaises(ValueError):
                replay.verify(self.run_dir)

    def test_inconsistent_evidence_even_with_updated_digests(self):
        for name in ("windows.json", "common/version.log", f"common/{replay.SOURCE.name}"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                original = self.files[name]
                self.files[name] = b"{}"
                report = copy.deepcopy(self.report)
                next(item for item in report["artifacts"] if item["path"] == name)["sha256"] = digest(b"{}")
                self.write_run(self.run_dir, report)
                self.files[name] = original
                replay.verify(self.run_dir)

    def test_unsafe_paths(self):
        for path in ("", "../probe.py", "/probe.py", "./probe.py", "a//b", "C:/file",
                     "x\\file", "NUL.txt", "file:stream", "manifest.json", "PROBE.PY", "a\x00b"):
            with self.subTest(path=path), self.assertRaisesRegex(ValueError, "path|duplicate"):
                report = copy.deepcopy(self.report)
                report["artifacts"][0]["path"] = path
                self.write_run(self.run_dir, report)
                replay.verify(self.run_dir)

    @unittest.skipUnless(os.name == "posix", "POSIX links and FIFO")
    def test_no_link_or_fifo_reads(self):
        outside = self.root / "outside"
        outside.write_bytes(self.data)
        artifact = self.run_dir / self.fixture
        for create in (lambda: artifact.symlink_to(outside), lambda: os.link(outside, artifact),
                       lambda: os.mkfifo(artifact)):
            artifact.unlink()
            create()
            with self.assertRaisesRegex(ValueError, "unsafe"):
                replay.verify(self.run_dir)
        artifact.unlink()
        artifact.parent.rmdir()
        artifact.parent.symlink_to(self.root, target_is_directory=True)
        with self.assertRaisesRegex(ValueError, "unsafe"):
            replay.verify(self.run_dir)

    def test_size_limits(self):
        for limit in ("MAX_MANIFEST", "MAX_FIXTURE", "MAX_TOTAL", "MAX_ENTRIES"):
            with self.subTest(limit=limit), patch.object(replay, limit, 1), self.assertRaises(ValueError):
                replay.read_fixture(self.run_dir, self.fixture)

    def test_compare_verified_runs(self):
        second = self.root / "candidate"
        candidate = copy.deepcopy(self.report)
        candidate["artifacts"].reverse()
        self.write_run(second, candidate)
        result = self.cli("--compare", second)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(any(json.loads(result.stdout).values()))

        candidate["platform"] = "darwin"
        del candidate["probes"]["windows"], self.files["windows.json"]
        (second / "windows.json").unlink()
        candidate["probes"]["macos"] = {"status": "missing"}
        common = candidate["probes"]["common"]
        common["platform"] = "darwin"
        common["targets"]["spirv"]["validation"]["status"] = "failed"
        self.add_records(candidate)
        candidate["artifacts"][1]["sha256"] = digest(b"changed")
        self.write_run(second, candidate)
        self.assertEqual(self.cli("--compare", second).returncode, 2)
        (second / "probe.py").write_bytes(b"changed")
        result = self.cli("--compare", second)
        self.assertEqual(result.returncode, 1, result.stderr)
        diff = json.loads(result.stdout)
        self.assertEqual(diff["metadata"]["platform"], {"before": "win32", "after": "darwin"})
        self.assertEqual(diff["probes"]["windows"], {"before": self.report["probes"]["windows"]})
        self.assertEqual(diff["probes"]["macos"], {"after": {"status": "missing"}})
        self.assertEqual(diff["probes"]["common"]["targets"]["spirv"]["validation"],
                         {"status": {"before": "passed", "after": "failed"}})
        self.assertEqual(diff["artifacts"]["probe.py"]["after"], digest(b"changed"))


if __name__ == "__main__":
    unittest.main()
