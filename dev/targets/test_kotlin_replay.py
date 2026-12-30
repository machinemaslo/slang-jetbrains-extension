"""Offline bridge tests: python3 -B -m unittest dev.targets.test_kotlin_replay"""

from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

if __package__:
    from . import evidence, kotlin_replay
else:
    import evidence
    import kotlin_replay


class KotlinReplayTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.bundles = self.root / "bundles"
        self.bundles.mkdir()
        self.output = self.root / "output"
        self.output.mkdir()

    def bundle(self, name, platform="linux", passed=("spirv",), omit=None):
        root = self.bundles / name
        common = root / "common"
        common.mkdir(parents=True)
        (common / evidence.SOURCE.name).write_bytes(evidence.SOURCE.read_bytes())
        (common / "version.log").write_bytes(b"1\n")
        probes = {"common": {"platform": platform, "compiler": {"version": "1"}}}
        if platform in evidence.NATIVE:
            probes[evidence.NATIVE[platform]] = {"status": "passed"}
        for key, result in probes.items():
            evidence.save(root / f"{key}.json", result)
        (root / "replay.py").write_bytes(b"raise AssertionError('untrusted code')\n")
        report = {}
        for target in ("spirv", "dxil", "dxbc"):
            status = "missing" if target == "dxbc" else "failed"
            report[target] = {"status": "passed" if target in passed else status}
            directory = root / "stages" / target
            directory.mkdir(parents=True)
            for stage in ("vertex", "matching", "mismatch"):
                if (target, stage) != omit:
                    (directory / f"{stage}.bin").write_bytes(f"{platform}/{target}/{stage}".encode() + b"\0\xff")
        sources = {}
        for source in Path(__file__).with_name("stages").glob("*.slang"):
            (root / "stages" / source.name).write_bytes(source.read_bytes())
            sources[source.name] = evidence.sha256(source)
        probes["common"]["stages"] = report
        evidence.save(root / "common.json", probes["common"])
        evidence.save(root / "stages/report.json", {"sources": sources, "tools": {}, "targets": report})
        evidence.save(root / "manifest.json", {
            "schemaVersion": 1, "platform": platform, "compilerVersion": "1", "probes": probes,
            "sourceSha256": evidence.sha256(evidence.SOURCE), "artifacts": evidence.inventory(root),
        })
        return root

    def cli(self, root):
        return subprocess.run(
            [sys.executable, "-IB", kotlin_replay.__file__, "--bundles", root, "--output", self.output],
            cwd=root, capture_output=True, timeout=10,
        )

    def test_single_isolated_bundle(self):
        root = self.bundle("run")
        self.output.rmdir()
        result = self.cli(root)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([path.name for path in (self.output / "linux").iterdir()], ["spirv"])
        self.assertEqual((self.output / "linux/spirv/vertex.bin").read_bytes(), b"linux/spirv/vertex\0\xff")

    def test_only_passed_binaries_across_platforms(self):
        expected = {}
        for platform, targets in (("win32", ("dxil", "dxbc")), ("darwin", ("spirv",)), ("linux", ("dxil",))):
            root = self.bundle(f"run-{platform}", platform, targets)
            for target in targets:
                for path in (root / "stages" / target).iterdir():
                    expected[f"{platform}/{target}/{path.name}"] = path.read_bytes()
        result = self.cli(self.bundles)
        self.assertEqual(result.returncode, 0, result.stderr)
        actual = {path.relative_to(self.output).as_posix(): path.read_bytes()
                  for path in self.output.rglob("*") if path.is_file()}
        self.assertEqual(actual, expected)

    def rejected(self, reason):
        result = self.cli(self.bundles)
        self.assertEqual(result.returncode, 2, result.stderr)
        self.assertIn(reason, result.stderr)
        self.assertEqual(list(self.output.iterdir()), [])

    def test_tampering_even_outside_selected_triples(self):
        self.bundle("first")
        root = self.bundle("second", "darwin")
        for name in ("stages/report.json", "stages/spirv/vertex.bin", "stages/dxbc/mismatch.bin", "replay.py"):
            path = root / name
            original = path.read_bytes()
            path.write_bytes(b"changed")
            self.rejected(b"sha256 mismatch")
            path.write_bytes(original)

    def test_duplicate_platform(self):
        self.bundle("first")
        self.bundle("second", passed=("dxil",))
        self.rejected(b"duplicate platform")

    def test_removed_manifest_does_not_hide_a_bundle(self):
        self.bundle("first")
        root = self.bundle("second", "darwin")
        (root / "manifest.json").unlink()
        self.rejected(b"missing manifest")

    def test_invalid_verified_status(self):
        root = self.bundle("run")
        report = evidence.load(root / "stages/report.json")
        report["targets"]["dxil"]["status"] = "unknown"
        self.replace_report(root, report)
        self.rejected(b"invalid stage status")

    def replace_report(self, root, report):
        evidence.save(root / "stages/report.json", report)
        manifest = evidence.load(root / "manifest.json")
        manifest["probes"]["common"]["stages"] = report["targets"]
        evidence.save(root / "common.json", manifest["probes"]["common"])
        manifest["artifacts"] = evidence.inventory(root)
        evidence.save(root / "manifest.json", manifest)

    def test_collector_fixture_hashes(self):
        root = self.bundle("run")
        report = evidence.load(root / "stages/report.json")
        targets = report["targets"]
        fixtures = {
            path.stem: {"status": "passed", "output": path.name, "sha256": evidence.sha256(path)}
            for path in (root / "stages/spirv").iterdir()
        }
        targets["spirv"]["fixtures"] = fixtures
        digest = fixtures["matching"]["sha256"]
        fixtures["matching"]["sha256"] = "0" * 64
        self.replace_report(root, report)
        self.rejected(b"inconsistent stage fixture")
        fixtures["matching"]["sha256"] = digest
        self.replace_report(root, report)
        result = self.cli(root)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_no_passed_triple_in_one_bundle(self):
        self.rejected(b"no bundles")
        self.bundle("first")
        self.bundle("second", "darwin", passed=())
        self.rejected(b"no passed stage triples")

    def test_incomplete_passed_triple(self):
        self.bundle("run", passed=("spirv", "dxil"), omit=("dxil", "matching"))
        self.rejected(b"unknown fixture")

    def test_nonempty_output(self):
        root = self.bundle("run")
        marker = self.output / "keep"
        marker.write_bytes(b"unchanged")
        self.assertEqual(self.cli(root).returncode, 2)
        self.assertEqual(list(self.output.iterdir()), [marker])
        self.assertEqual(marker.read_bytes(), b"unchanged")
