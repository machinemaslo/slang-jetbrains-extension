"""Run with python -B -m unittest dev.targets.test_run. No SDK required."""

from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

if __package__:
    from . import run
else:
    import run


class TargetRunTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.output = self.root / "fixture directory"
        self.compiler = self.root / "slangc"
        self.compiler.write_bytes(b"fake compiler")
        self.validator = self.root / "spirv-val"
        self.validator.write_bytes(b"fake validator")
        self.validation_exit = 0
        self.generate = True
        self.reflection = {"parameters": [], "entryPoints": [{"name": "main", "stage": "compute"}]}
        self.commands = []

    def execute(self, command, cwd, stdout, **options):
        self.commands.append(command)
        code = 0
        if command[1:] == ["-version"]:
            stdout.write(b"2026.22\n")
        elif command[1:] == ["-h", "target"]:
            stdout.write(b"Target\n  none\n  spirv: SPIR-V\n  dxil: DXIL\n  c: C\n")
        elif command[1:] == ["--version"]:
            stdout.write(b"validator 1\n")
        elif command[0] == str(self.validator):
            code = self.validation_exit
        elif "-no-codegen" in command:
            if "c" in command:
                code = 1
            else:
                run.evidence.save(cwd / command[command.index("-reflection-json") + 1], self.reflection)
        elif "dxil" in command:
            stdout.write(b"failed to load downstream compiler 'dxc'")
            code = 1
        elif self.generate:
            (cwd / command[command.index("-o") + 1]).write_bytes(b"\x03\x02#\x07" + bytes(16))
        return subprocess.CompletedProcess(command, code)

    def collect(self, system="linux", validator=True):
        def stages(compiler, output):
            directory = output / "stages"
            directory.mkdir()
            sources = {}
            for source in run.stages.SOURCE.glob("*.slang"):
                (directory / source.name).write_bytes(source.read_bytes())
                sources[source.name] = run.evidence.sha256(source)
            run.evidence.save(directory / "report.json", {"targets": {}, "sources": sources})
            return {}

        with patch.object(run.sys, "platform", system), \
                patch.object(run.stages, "collect", side_effect=stages), \
                patch.object(subprocess, "run", side_effect=self.execute), \
                patch.object(run.shutil, "which", return_value=str(self.validator) if validator else None):
            return run.collect(self.compiler, self.output)

    def test_round_trip_and_provenance(self):
        manifest = self.collect()
        self.assertEqual(run.verify(self.output), manifest)
        self.assertEqual(manifest["compilerVersion"], "2026.22")
        common = manifest["probes"]["common"]
        self.assertEqual(common["compiler"]["sha256"], run.evidence.sha256(self.compiler))
        self.assertEqual(common["tools"]["spirv-val"]["version"], "validator 1")
        targets = common["targets"]
        self.assertEqual(targets["c"]["noCodegen"]["status"], "failed")
        self.assertEqual(targets["dxil"]["noCodegen"]["status"], "passed")
        self.assertEqual(targets["dxil"]["artifact"]["status"], "missing")
        self.assertEqual(targets["dxil"]["validation"]["status"], "skipped")
        spirv = targets["spirv"]
        self.assertIn("-no-codegen", spirv["noCodegen"]["command"])
        self.assertNotIn("-no-codegen", spirv["artifact"]["command"])
        for phase in spirv.values():
            self.assertEqual(phase["status"], "passed")
            self.assertIn(phase["command"], self.commands)
        with self.assertRaisesRegex(ValueError, "empty directory"):
            self.collect()

    def test_native_dispatch_and_nested_artifacts(self):
        for system, name in (("win32", "windows"), ("darwin", "macos")):
            with self.subTest(system=system), patch.object(run.importlib, "import_module") as module:
                self.output = self.root / system

                def probe(slangc, output, source):
                    self.assertEqual((slangc, output, source), (self.compiler, self.output.resolve(), run.evidence.SOURCE))
                    (output / "nested").mkdir()
                    (output / "nested/native.log").write_bytes(b"native")
                    return {"status": "passed"}

                module.return_value.probe.side_effect = probe
                report = self.collect(system)
                self.assertEqual(module.call_args.args[0].lstrip("."), name)
                self.assertEqual(report["probes"][name], {"status": "passed"})
                self.assertIn("nested/native.log", [item["path"] for item in report["artifacts"]])
                self.assertEqual(run.verify(self.output), report)

    def test_zero_exit_without_evidence(self):
        self.reflection["entryPoints"][0]["name"] = "other"
        self.generate = False
        target = self.collect()["probes"]["common"]["targets"]["spirv"]
        self.assertEqual(target["noCodegen"]["status"], "failed")
        self.assertEqual(target["artifact"]["status"], "failed")
        self.assertEqual(target["validation"]["status"], "skipped")

    def test_validator_rejection_and_absence(self):
        self.validation_exit = 1
        for validator, expected in ((True, "failed"), (False, "missing")):
            self.output = self.root / expected
            report = self.collect(validator=validator)
            phases = report["probes"]["common"]["targets"]["spirv"]
            self.assertEqual(phases["artifact"]["status"], "passed")
            self.assertEqual(phases["validation"]["status"], expected)
            with self.assertRaisesRegex(ValueError, "spirv.validation"):
                run.check_required(report)

    def test_recompilation_requires_a_fresh_container_and_llvm_is_verify_only(self):
        self.assertEqual(("opt", ["-passes=verify", "-disable-output", "fill.ll"]),
                         run.validator_recipe("llvm-shader-ir", "fill.ll"))
        self.output.mkdir()
        artifact = {"status": "passed", "output": "fill.hlsl"}
        with patch.object(run.shutil, "which", return_value=str(self.validator)), \
                patch.object(subprocess, "run", side_effect=self.execute):
            result = run.validate(self.output, {}, "hlsl", artifact)
        self.assertEqual(result["exitCode"], 0)
        self.assertEqual(result["status"], "failed")
        self.assertIn("missing or empty output", result["reason"])
        self.assertEqual(self.commands[-1][1:], ["-E", "main", "-T", "cs_6_0", "-Fo", "hlsl.dxil", "fill.hlsl"])

    def test_manifest_and_file_tampering(self):
        report = self.collect()
        manifest = self.output / "manifest.json"
        report["compilerVersion"] = "other"
        run.evidence.save(manifest, report)
        with self.assertRaisesRegex(ValueError, "compiler version"):
            run.verify(self.output)
        report["compilerVersion"] = "2026.22"
        report["probes"]["common"]["targets"]["spirv"]["artifact"]["command"].append("-no-codegen")
        run.evidence.save(manifest, report)
        with self.assertRaisesRegex(ValueError, "inconsistent"):
            run.verify(self.output)
        run.evidence.save(self.output / "common.json", report["probes"]["common"])
        report["artifacts"] = run.evidence.inventory(self.output)
        run.evidence.save(manifest, report)
        with self.assertRaisesRegex(ValueError, "recipe"):
            run.verify(self.output)
        (self.output / "common/fill.spv").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "sha256"):
            run.verify(self.output)


if __name__ == "__main__":
    unittest.main()
