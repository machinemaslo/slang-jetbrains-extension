"""Run with python -B -m unittest dev.targets.test_run. No SDK required."""

from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from dev.targets.test_specialized import container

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
        self.extra_targets = ()
        self.vm_output = b"SVMCd\0\0\0SVFN\4\0\0\0" + bytes(4) + b"SVKN\14\0\0\0RIFF" + bytes(8)
        self.reflection = {"parameters": [], "entryPoints": [{"name": "main", "stage": "compute"}]}
        self.commands = []

    def execute(self, command, cwd, stdout, **options):
        self.commands.append(command)
        code = 0
        if command[1:] == ["-version"]:
            stdout.write(b"2026.22\n")
        elif command[1:] == ["-h", "target"]:
            stdout.write(b"Target\n  none\n  spirv: SPIR-V\n  dxil: DXIL\n  c: C\n")
            for target in self.extra_targets:
                stdout.write(f"  {target}\n".encode())
        elif command[1:] == ["--version"]:
            stdout.write(b"validator 1\n")
        elif command[0] == str(self.validator):
            code = self.validation_exit
            if "-o" in command and code == 0:
                (cwd / command[command.index("-o") + 1]).write_bytes(b"\x03\x02#\x07" + bytes(16))
        elif "-no-codegen" in command:
            if "c" in command:
                code = 1
            else:
                run.evidence.save(cwd / command[command.index("-reflection-json") + 1], self.reflection)
        elif "dxil" in command:
            stdout.write(b"failed to load downstream compiler 'dxc'")
            code = 1
        elif self.generate:
            data = self.vm_output if "slangvm" in command else b"\x03\x02#\x07" + bytes(16)
            (cwd / command[command.index("-o") + 1]).write_bytes(data)
        return subprocess.CompletedProcess(command, code)

    def collect(self, system="linux", validator=True, extended=False):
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
            return run.collect(self.compiler, self.output, extended=extended)

    def save_common(self, manifest):
        run.evidence.save(self.output / "common.json", manifest["probes"]["common"])
        manifest["artifacts"] = run.evidence.inventory(self.output)
        run.evidence.save(self.output / "manifest.json", manifest)

    def test_recipe_v3_collects_additional_artifacts_and_assembly_profiles(self):
        self.vm_output = container()
        self.extra_targets = ("hpp", "cuh", "slangvm", "spirv-asm", "dxil-asm", "dxbc-asm",
                              "metallib-asm", "wgsl-spirv-asm")
        manifest = self.collect()
        common = manifest["probes"]["common"]
        self.assertEqual(common["recipeVersion"], 3)
        for target in ("c", *self.extra_targets):
            with self.subTest(target=target):
                record = common["targets"][target]
                self.assertEqual(record["artifact"]["output"], f"fill.{target}")
                checked = target in ("c", "hpp", "slangvm", "spirv-asm", "wgsl-spirv-asm")
                self.assertEqual(record["validation"]["status"], "passed" if checked else "skipped")
                for phase in ("noCodegen", "artifact"):
                    command = record[phase]["command"]
                    if target in ("dxil-asm", "dxbc-asm"):
                        profile = "sm_6_0" if target == "dxil-asm" else "sm_5_0"
                        self.assertEqual(command[command.index("-profile") + 1], profile)
                    else:
                        self.assertNotIn("-profile", command)

    def test_legacy_recipe_replays_frontend_only_targets_without_assembly_profile(self):
        self.extra_targets = ("dxil-asm",)
        manifest = self.collect()
        common = manifest["probes"]["common"]
        for target in ("c", "dxil-asm"):
            record = common["targets"][target]
            artifact = record.pop("artifact")
            record.pop("validation")
            for key in ("log", "output"):
                (self.output / "common" / artifact[key]).unlink()
        command = common["targets"]["dxil-asm"]["noCodegen"]["command"]
        index = command.index("-profile")
        del command[index:index + 2]
        self.save_common(manifest)
        with self.assertRaisesRegex(ValueError, "incomplete phases"):
            run.verify(self.output)

        del common["recipeVersion"]
        self.save_common(manifest)
        self.assertEqual(run.verify(self.output), manifest)
        common["recipeVersion"] = 1
        self.save_common(manifest)
        self.assertEqual(run.verify(self.output), manifest)

    def test_replay_rejects_unknown_and_non_integer_recipe_versions(self):
        manifest = self.collect()
        for version in (0, 4, True, 2.0, "2", None):
            with self.subTest(version=version):
                manifest["probes"]["common"]["recipeVersion"] = version
                self.save_common(manifest)
                with self.assertRaisesRegex(ValueError, "recipe version"):
                    run.verify(self.output)

    def test_assembly_replay_binds_both_steps_and_preserves_v2(self):
        self.extra_targets = ("spirv-asm",)
        manifest = self.collect()
        common = manifest["probes"]["common"]
        record = common["targets"]["spirv-asm"]
        result = record["validation"]
        self.assertEqual(result["assembly"]["output"], "spirv-asm.spv")
        self.assertEqual(result["verification"]["command"][-1], "spirv-asm.spv")
        result["verification"]["command"][-1] = "fill.spv"
        self.save_common(manifest)
        with self.assertRaisesRegex(ValueError, "recipe"):
            run.verify(self.output)
        record["validation"] = {"status": "passed"}
        self.save_common(manifest)
        with self.assertRaisesRegex(ValueError, "malformed"):
            run.verify(self.output)
        common["recipeVersion"] = 2
        for name in ("c", "spirv-asm"):
            common["targets"][name]["validation"] = {"status": "skipped"}
        self.save_common(manifest)
        self.assertEqual(run.verify(self.output), manifest)

    def test_assembly_requires_successful_validation_of_assembled_binary(self):
        self.extra_targets = ("spirv-asm",)
        original = self.execute

        def reject(command, **kwargs):
            result = original(command, **kwargs)
            if command[-1] == "spirv-asm.spv" and "-o" not in command:
                result.returncode = 1
            return result

        self.execute = reject
        report = self.collect()
        result = report["probes"]["common"]["targets"]["spirv-asm"]["validation"]
        self.assertEqual(result["assembly"]["status"], "passed")
        self.assertEqual(result["status"], "failed")
        with self.assertRaisesRegex(ValueError, "spirv-asm.validation"):
            run.check_required(report)

    def test_malformed_vm_artifact_fails_collection_phase_and_replay_of_claimed_success(self):
        path = self.root / "truncated.slangvm"
        for length in (4, 20, 32, len(self.vm_output) - 1):
            path.write_bytes(self.vm_output[:length])
            with self.assertRaisesRegex(ValueError, "Slang VM"):
                run.check_output(path)
        self.extra_targets = ("slangvm",)
        self.vm_output = b"DXBC" + bytes(16)
        manifest = self.collect()
        record = manifest["probes"]["common"]["targets"]["slangvm"]
        artifact = record["artifact"]
        self.assertEqual(artifact["exitCode"], 0)
        self.assertEqual(artifact["status"], "failed")
        self.assertIn("Slang VM", artifact["reason"])
        self.assertEqual(record["validation"]["status"], "skipped")

        artifact.update(status="passed", output="fill.slangvm")
        del artifact["reason"]
        self.save_common(manifest)
        with self.assertRaisesRegex(ValueError, "Slang VM"):
            run.verify(self.output)

    def test_cuda_rehashed_contradictions_are_rejected_by_both_verifiers(self):
        from dev.targets import cuda
        from dev.targets.test_cuda import PTX, ELF

        manifest = self.collect()
        (self.output / "common/fill.ptx").write_bytes(PTX + b"\0")
        (self.output / "common/fill.cu").write_bytes(b"kernel")

        def execute(args, cwd, stdout, **options):
            if args[-1] == "assembled.cubin":
                (cwd / args[-1]).write_bytes(ELF)
                code = 0
            elif args[-1] == "ptxas-negative.cubin":
                stdout.write(b"error: invalid_slang_ptx\n")
                code = 255
            elif args[-1] == "nvcc.ptx":
                (cwd / args[-1]).write_bytes(PTX)
                code = 0
            else:
                self.assertEqual("nvcc-negative.ptx", args[-1])
                stdout.write(b"error: SLANG_INVALID_CUDA\n")
                code = 1
            return subprocess.CompletedProcess(args, code)

        with (patch.object(subprocess, "run", side_effect=execute),
              patch.object(cuda.shutil, "which", lambda name: name)):
            probe = cuda.probe(self.compiler, self.output, run.evidence.SOURCE)
        # Synthesize historical driver evidence; new producers never launch CUDA.
        probe["commands"]["dispatch"] = {
            "command": ["python", "-I", "-B", "/cuda/readback.py", "/common/fill.ptx"],
            "log": "dispatch.log", "exitCode": 77, "status": "failed",
        }
        probe["runtime"].update(reason="missing driver", input="common/fill.ptx")
        (self.output / "cuda/dispatch.log").write_bytes(b"missing driver\n")
        # The recorded producer is Linux, including when testing replay on Windows.
        for cmd in probe["commands"].values():
            cmd["command"] = [arg.replace("\\", "/") for arg in cmd["command"]]
        absent = {"status": "unavailable", "reason": "test"}
        skip = {"validation": absent, "runtime": absent}
        manifest["probes"]["common"]["backendProbes"] = {"cuda": probe, "wgsl": skip, "cpu": skip}
        self.save_common(manifest)
        self.assertEqual(run.verify(self.output), manifest)

        def reject():
            self.save_common(manifest)
            for verify in (run.evidence.verify, run.verify):
                with self.assertRaisesRegex(ValueError, "CUDA"):
                    verify(self.output)

        probe["runtime"]["status"] = "passed"
        reject()
        probe["commands"]["dispatch"].update(status="passed", exitCode=0)
        reject()
        probe["runtime"]["reason"] = "tile: 2 3 4 5 6 7"
        (self.output / "cuda/dispatch.log").write_bytes(b"tile: 2 3 4 5 6 7\n")
        self.save_common(manifest)
        self.assertEqual(run.verify(self.output), manifest)
        probe["runtime"]["input"] = "cuda/cu.ptx"
        reject()
        probe["runtime"]["input"] = "common/fill.ptx"
        (self.output / "cuda/nvcc-negative.log").write_bytes(b"unrelated error")
        reject()
        (self.output / "cuda/nvcc-negative.log").write_bytes(b"SLANG_INVALID_CUDA")
        (self.output / "cuda/nvcc.ptx").write_bytes(b"wrong kernel")
        reject()
        (self.output / "cuda/nvcc.ptx").write_bytes(PTX)
        (self.output / "cuda/ptxas-negative.log").write_bytes(b"unrelated error")
        reject()
        (self.output / "cuda/ptxas-negative.log").write_bytes(b"invalid_slang_ptx")
        (self.output / "common/fill.ptx").write_bytes(PTX + b"changed")
        reject()

    def test_extended_collection_is_explicit_and_replay_never_imports_helpers(self):
        def backend(name, compiler, output):
            status = {"status": "passed"} if name != "cuda" else {"status": "unavailable", "reason": "no device"}
            return {"validation": status, "runtime": {"status": "unavailable", "reason": "no device"}}

        with patch.object(run, "collect_probe", side_effect=backend) as collect:
            manifest = self.collect(extended=True)
            self.assertEqual([call.args[0] for call in collect.call_args_list], ["cpu", "wgsl", "cuda"])
        with patch.object(run.importlib, "import_module", side_effect=AssertionError("offline replay")):
            self.assertEqual(run.verify(self.output), manifest)

        common = manifest["probes"]["common"]
        for backend in ("cpu", "wgsl"):
            result = common["backendProbes"][backend]
            previous = result["runtime"]
            result["runtime"] = {"status": "passed"}
            run.evidence.save(self.output / "common.json", common)
            manifest["artifacts"] = run.evidence.inventory(self.output)
            run.evidence.save(self.output / "manifest.json", manifest)
            with self.assertRaisesRegex(ValueError, "readback|stale wgsl"):
                run.verify(self.output)
            result["runtime"] = previous
        del common["backendProbes"]["cuda"]
        run.evidence.save(self.output / "common.json", common)
        manifest["artifacts"] = run.evidence.inventory(self.output)
        run.evidence.save(self.output / "manifest.json", manifest)
        with self.assertRaisesRegex(ValueError, "backend inventory"):
            run.verify(self.output)

    def test_extended_ci_distinguishes_unavailable_devices_from_failed_execution(self):
        passed = {"status": "passed"}
        unavailable = {"status": "unavailable", "reason": "no device"}
        common = {
            "targets": {name: {"artifact": passed, "validation": passed}
                        for name in ("spirv", "glsl", "hlsl", "metal", "wgsl", "cpp")},
            "stages": {"spirv": passed},
            "backendProbes": {
                "cpu": {"validation": passed, "runtime": passed},
                "wgsl": {"validation": passed, "runtime": passed},
                "cuda": {"validation": unavailable, "runtime": unavailable},
            },
        }
        manifest = {"platform": "linux", "probes": {"common": common}}
        run.check_required(manifest)
        common["backendProbes"]["cuda"]["runtime"] = {"status": "failed"}
        with self.assertRaisesRegex(ValueError, "cuda.runtime"):
            run.check_required(manifest)
        common["backendProbes"]["wgsl"]["validation"] = unavailable
        with self.assertRaisesRegex(ValueError, "wgsl.validation"):
            run.check_required(manifest)

    def test_ci_rejects_unavailable_native_readbacks(self):
        passed = {"status": "passed"}
        common = {"recipeVersion": 3, "targets": {
            name: {"artifact": passed, "validation": passed}
            for name in ("spirv", "spirv-asm", "slangvm", "glsl", "hlsl", "metal", "wgsl",
                         "metallib", "metallib-asm", "dxil", "dxil-asm", "dxbc", "dxbc-asm")
        }, "stages": {target: passed for target in ("spirv", "dxil", "dxbc")}}
        metal = {"compile": passed, "runtime": passed, "library-runtime": passed}
        windows = {"warp_build": passed, "directory": "directx"}
        artifacts = []
        for target in ("dxil", "dxbc"):
            for check in ("identity", "rejection", "dump"):
                windows[f"{target}_{check}"] = passed
            windows[f"{target}_artifact"] = {**passed, "sha256": target}
            for folder in ("common", "directx"):
                artifacts.append({"path": f"{folder}/fill.{target}", "sha256": target})
        warp = ("d3d11_warp", "d3d12_warp", "d3d11_dispatch", "d3d12_dispatch")
        windows.update(dict.fromkeys(warp, passed))
        for platform, key, native, checks in (("win32", "windows", windows, warp),
                                               ("darwin", "macos", metal, ("runtime", "library-runtime"))):
            manifest = {"platform": platform, "probes": {"common": common, key: native}, "artifacts": artifacts}
            run.check_required(manifest)
            for name in checks:
                with patch.dict(native, {name: {"status": "missing" if name.endswith("_warp") else "unavailable"}}):
                    with self.assertRaises(ValueError, msg=name):
                        run.check_required(manifest)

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
