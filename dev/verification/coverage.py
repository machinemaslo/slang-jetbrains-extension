"""Slang 2026.22 contracts. Paths refer to checks performed by the native collectors."""

import os
from pathlib import Path
import re
from statistics import median
import subprocess
import sys

from dev.gpu_validation import TEST_SUITES as STRESS
from dev.targets.replay import parse_json
from .model import ROOT, TRIPLETS


# Each native output fixture has one owner. The collector also verifies the
# relationship between the input, independent tool invocation and its product.
OUTPUTS = {
    "spirv": ("linux", "validation", "common.stages.spirv"),
    "spirv-asm": ("linux", "validation"),
    "glsl": ("linux", "validation"),
    "cpp": ("linux", "validation", "common.backendProbes.cpu.validation", "common.backendProbes.cpu.runtime"),
    "llvm-shader-ir": ("linux", "validation"),
    "wgsl": ("linux", "common.backendProbes.wgsl.validation", "common.backendProbes.wgsl.runtime"),
    "cuda": ("linux", "common.backendProbes.cuda.checks.nvrtc", "common.backendProbes.cuda.checks.cuda"),
    "ptx": ("linux", "common.backendProbes.cuda.checks.ptx"),
    "hlsl": ("win32", "validation"),
    "dxil": ("win32", "validation", "common.stages.dxil", "windows.dxil_rejection", "windows.d3d12_dispatch",
             "windows.d3d12_warp"),
    "dxbc": ("win32", "validation", "common.stages.dxbc", "windows.dxbc_rejection", "windows.d3d11_dispatch",
             "windows.d3d11_warp"),
    "dxil-asm": ("win32", "validation"),
    "dxbc-asm": ("win32", "validation"),
    "metal": ("darwin", "macos.compile", "macos.layout", "macos.negative-metal", "macos.runtime"),
    "metallib": ("darwin", "validation", "macos.negative-entry", "macos.library-runtime"),
    "metallib-asm": ("darwin", "validation"),
}
RECOGNIZED = {
    "c", "hpp", "torch", "host-cpp", "exe", "shader-sharedlib", "sharedlib", "cuh", "cuobj", "host-callable",
    "object-code", "host-host-callable", "wgsl-spirv-asm", "wgsl-spirv", "slangvm", "host-object-code", "llvm-host-ir",
}
# These generation contracts are checked by the plugin outside the native collector.
PLUGIN_OUTPUTS = {"slangvm", "hpp", "cuh"}
TARGETS = sorted(set(OUTPUTS) | RECOGNIZED)
REJECTIONS = {"c": "E36107", "cuobj": "E52009", "host-cpp": "E52009", "torch": "E52009"}
UNITTEST = {"engine", "harness", "metrics", "ranges", "reflection", "sdk"}
CAPTURE_SUITES = {"software", "software-ide", "benchmark", "stability"}
STRICT = "ShaderCompilationTest.installedToolchainChecksEverySupportedLinuxFixtureWithoutSkipping"
CASES = {
    "validation-benchmark": ("ValidationBenchmarkTest.requestThroughPublication", "ValidationBenchmarkTest.automaticSaveAndTyping",
                             "ValidationBenchmarkTest.computeSafetyAcrossEdits"),
    "plugin": (
        "ShaderOutputTest.recognizesAllConcreteSlangOutputsAndAliases",
        "ShaderOutputTest.selectableTargetsUseVerifiedArtifactSuffixesAndDownstreamCompilers",
        "ShaderOutputTest.selectableTargetsAcceptOnlyVerifiedProfiles",
        "ShaderOutputTest.onlyMatchingProfilesRoundTripIncludingEmptySourceDefaults",
        "ShaderCompilationTest.recognizedTargetsAndAliasesMatchInstalledCompiler",
        "ShaderCompilationTest.everyTargetReportsSourceErrors",
        "ShaderCompilationTest.frontendTargetsNeverPublishAnArtifact",
        "ShaderCompilationTest.exportedHeadersContainDeclarationsAndKeepTheirOwnExtensions",
        "ShaderBuildConfigurableTest.deviceProfilesFollowEditsAndVariantSelection",
        "ShaderCompilationTest.validatesRealVmFramingAndRejectsCorruptLengths",
        "ShaderCompilationTest.eachSelectableOutputDistinguishesMissingValidatorsFromUnsupportedChecks",
        "ShaderCompilationTest.compiledPipelineUsesRealLocationsDescriptorsAndBufferOffsets",
        "ShaderCompilationTest.missingValidatorStillAllowsArtifactDecoding",
        "StageSelectionTest.comparesOnlySelectedCurrentArtifactsWithoutHostFiles",
        "ShaderBuildUiTest.missingValidatorKeepsTheBuildUsableAndMarksPartialCoverage",
    ),
    "output-tools": (STRICT, "ShaderValidationTest.automaticChecksRejectOverlappingOutputAndClearAfterRepair"),
    "mcp": ("McpCallsTest.listsSlangToolsWithDescriptionsAndSchemas", "McpCallsTest.callsRegisteredTools",
            "McpRegistrationTest.contributesNamedToolsToTheRealMcpExtensionPoint",
            "McpRouterVisibilityTest.marksEverySlangToolAsAlwaysIncluded"),
    "backend.replay": ("RecordedTargetTest.recordedStageInterfaces",),
    "software-ide": (
        "RenderDocRuntimeTest.readsStandalonePlaygroundCapture",
        "CaptureWorkspaceTest.editingOnlyTheExtendedFramePreservesTheBasicCapture",
        "CaptureImportActionTest.launchesAndRequestsOneFrame",
        "CaptureImportActionTest.configuredRunQueuesAndImportsWithoutManualAnalysis",
        "CompilationDatabaseTest.reproducesStrippedBinaryWithoutManifest",
        "LivePreviewTest.modifiedOutputIsIsolatedAndRestored",
        "LivePreviewTest.computeReplacementChangesTheRecordAndRejectsLayoutChanges",
        "LivePreviewTest.compilesUnsavedIncludesFromTheOverlay",
        "LivePreviewTest.rapidUnsavedEditsUpdatePreviewOnceAndResetRestoresBaseline",
    ),
    "benchmark": ("ResourceBenchmarkTest.reportWorkspaceLinks", "CaptureBenchmarkTest.runtimeLookup",
                  "CaptureBenchmarkTest.indexedWorkspace", "GpuScaleTest.realFrame"),
}
PLATFORM_CASES = {
    "linux": ("BufferLayoutTest.checksAllFiveFieldLayoutsAgainstCodegen", "PackingBenchmarkTest.snapshotAndPlanning",
              "ReflectionMetadataContractTest.benchmarkDirectLookup", "PlaygroundTest.resolvesAndRegeneratesThePlaygroundBindings"),
    "win32": ("BufferLayoutTest.matchesNativeDxilBufferOffsets",
              "ShaderCompilationTest.dxilBuildProducesADirectXContainerOrReportsMissingBackend",
              "ShaderCompilationTest.dxbcBuildProducesADirectXContainerOrReportsMissingBackend",
              "ReflectionRenameRegistrationTest.addressesOneVcxprojTargetInsteadOfTheSolution"),
    "darwin": ("RenderDocRuntimeTest.unavailableReplayDoesNotDisableShaderFacts",
               "ShaderCompilationTest.validatesMetalSourceAndLibraryWithXcode"),
}


def required_cases(name, platform):
    return list(CASES.get(name, ()) + (PLATFORM_CASES[platform] if name == "plugin" else ()))


def validate_frontend(rows):
    if not isinstance(rows, dict) or rows.keys() != set(TARGETS):
        raise ValueError("incomplete frontend target inventory")
    for target, result in rows.items():
        if not isinstance(result, dict) or result.get("negative") != "E30015":
            raise ValueError(f"{target}: missing frontend rejection")
        samples = result.get("positiveNs")
        if (not isinstance(samples, list) or len(samples) != 3
                or any(type(ns) != int or ns <= 0 for ns in samples)):
            raise ValueError(f"{target}: missing successful frontend timings")
        # Allow hosted CPU variance and a single slow launch per target.
        if median(samples) > 1_500_000_000:
            raise ValueError(f"{target}: median frontend time exceeds 1500 ms")


WORKLOADS = ("tiny", "small", "typical", "large", "shared", "variants", "complex", "stress")
REQUIRED_METRICS = {f"{workload}.{metric}" for workload in WORKLOADS for metric in (
    "edit.total", "edit.compiler", "edit.snapshots", "edit.validator", "edit.decode", "edit.commit",
    "edit.jvmAllocatedBytes", "hit.total", "error.total", "error.edt", "cancel.join",
)} | {f"{mode}.{metric}" for mode in ("SAVE", "TYPING") for metric in (
    "invalid.total", "repair.total", "repair.afterLookup", "evidence", "cachedLayoutHover",
)} | {f"compute.{target}.{case}.total" for target in ("spirv", "wgsl") for case in ("edit", "hit")}


def validate_row(name, platform, row):
    if name == "validation-benchmark":
        timings = row.get("timings")
        if not isinstance(timings, dict) or not REQUIRED_METRICS.issubset(timings):
            raise ValueError("incomplete validation benchmark")
        counts = set()
        for metric in REQUIRED_METRICS:
            values = timings[metric]
            if (not isinstance(values, list) or len(values) != 5 or any(type(v) is not int or v <= 0 for v in values)
                    or values[0] > 1000 or values[1:] != sorted(values[1:])):
                raise ValueError(f"invalid validation benchmark: {metric}")
            counts.add(values[0])
        if len(counts) != 1:
            raise ValueError("inconsistent validation benchmark counts")
    if name == "safety":
        from .safety import validate_matrix
        validate_matrix(row.get("safety"))
    if name == "frontend":
        validate_frontend(row.get("frontend"))
    if name in CAPTURE_SUITES:
        captures = row.get("captures")
        if (not isinstance(captures, list) or len(captures) != 2 or captures[0] == captures[1]
                or not all(isinstance(item, str) and re.fullmatch("[a-f0-9]{64}", item) for item in captures)):
            raise ValueError(f"{name}: missing distinct capture digests")
    cases = required_cases(name, platform)
    if cases and row.get("cases") != cases:
        raise ValueError(f"{name}: missing required IntelliJ tests")
    if name == "plugin":
        for field in ("executed", "excluded"):
            if not isinstance(row.get(field), list) or not all(isinstance(k, str) and k for k in row[field]):
                raise ValueError(f"missing plugin test inventory: {field}")
        if len(row["executed"]) != row.get("tests") or not set(cases).issubset(row["executed"]):
            raise ValueError("inconsistent plugin test inventory")
    if name == "stability":
        metrics = row.get("metrics")
        if (row.get("tier") != "medium" or not isinstance(metrics, dict) or metrics.keys() != STRESS.keys()
                or any(not isinstance(metrics[key], list) or not required.issubset(metrics[key])
                       for key, required in STRESS.items())):
            raise ValueError(f"{name}: incomplete medium metrics")
    if name in UNITTEST or name == "stability" or cases or "tests" in row:
        tests, skipped = row.get("tests"), row.get("skipped")
        minimum = 2 if name == "msbuild" else max(1, len(cases))
        if type(tests) != int or type(skipped) != int or skipped != 0 or tests < minimum:
            raise ValueError(f"{name}: missing or skipped required tests")
    if name in ("native", "extended", "backend.replay"):
        platforms = TRIPLETS if name == "backend.replay" else (platform,)
        if row.get("targets") != {key: contracts(key) for key in platforms}:
            raise ValueError(f"{name}: incomplete target coverage")


def check_registry():
    source = ROOT / "src/main/kotlin/slanglsp/build/targets/ShaderOutput.kt"
    entries = re.findall(r'^\s+[A-Z][A-Z_0-9]*\(\s*"([^"]+)"(?:,\s*"([^"]+)")?',
                         source.read_text(encoding="utf-8"), re.M)
    if (sorted(target for target, _ in entries) != TARGETS or RECOGNIZED.intersection(OUTPUTS)
            or {target for target, suffix in entries if suffix} != set(OUTPUTS) | PLUGIN_OUTPUTS
            or any(len(checks) < 2 or checks[0] not in TRIPLETS for checks in OUTPUTS.values())):
        raise ValueError("ShaderOutput changed: declare coverage for every Slang target")


def contracts(platform):
    requirements = {}
    for name in TARGETS:
        checks = [REJECTIONS.get(name, "reflection")]
        if name in OUTPUTS and OUTPUTS[name][0] == platform:
            checks.extend(("artifact", *OUTPUTS[name][1:]))
        requirements[name] = checks
    return requirements


def native(directory, platform, revision):
    """Derive coverage from the just-verified bundle; never execute recorded commands."""
    path = directory / "manifest.json"
    if path.stat().st_size > 4 << 20:
        raise ValueError("oversized manifest")
    manifest = parse_json(path.read_bytes())
    expected = contracts(platform)
    try:
        probes = manifest["probes"]
        common = probes["common"]
        targets = common["targets"]
        if (manifest["platform"] != platform or common["platform"] != platform
                or (revision and common.get("githubSha") != revision) or set(targets) != set(expected)):
            raise ValueError("wrong native platform, revision or target inventory")
        for name, checks in expected.items():
            target = targets[name]
            frontend = target["noCodegen"]
            if name in REJECTIONS:
                with (directory / "common" / f"{name}.frontend.log").open("rb") as log:
                    diagnostic = f"error[{REJECTIONS[name]}]:".encode()
                    if (frontend["status"] != "failed" or frontend["exitCode"] != (4294967295 if platform == "win32" else 255)
                            or not log.read(512).startswith(diagnostic)):
                        raise ValueError(f"{name}: expected {REJECTIONS[name]}")
            elif frontend["status"] != "passed":
                raise ValueError(f"{name}: missing frontend reflection")
            for check in checks[1:]:
                record = probes if "." in check else target
                for key in check.split("."):
                    record = record[key]
                if record["status"] != "passed":
                    raise ValueError(f"{name}: {check} did not pass")
    except (KeyError, TypeError, AttributeError) as error:
        raise ValueError(f"incomplete native target evidence: {error}") from error
    return expected


def collect(name, directory):
    if name in ("native", "extended"):
        return {sys.platform: native(directory, sys.platform, os.getenv("GITHUB_SHA"))}
    if name == "backend.replay":
        root = Path(os.environ["SLANG_TARGET_BUNDLES"])
        revision = os.getenv("GITHUB_SHA")
        if not revision:
            revision = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
        return {platform: native(root / f"target-validation-{triplet}-{revision}", platform, revision)
                for platform, triplet in TRIPLETS.items()}
    return {}


def focused(target, platform=sys.platform):
    if target not in OUTPUTS:
        return ("frontend", "plugin", "extended") if platform == "linux" else ("plugin", "native")
    owner = OUTPUTS[target][0]
    if owner != platform:
        raise ValueError(f"{target} requires {owner} for native validation")
    if target in ("cuda", "ptx"):
        return ("frontend", "backend.cuda", "output-tools")
    if platform != "linux":
        return ("plugin", "native")
    return ("frontend", "safety", "plugin", "extended", "reflection", "output-tools")
