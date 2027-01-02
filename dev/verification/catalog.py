"""Suite inventory. Keep publishing and hosted-only gates out of local execution."""

from importlib.util import find_spec
import os
from pathlib import Path
import platform
import shutil
import sys

from dev.gpu_validation import TEST_SUITES as STRESS
from .model import ROOT, WRAPPER, Suite


def gradle(*tasks, requires=(), needs=(), env=(), junit=(), preserve=()):
    return Suite(("./" + WRAPPER, *tasks, "--stacktrace", "--console=plain"),
                 ("java", "wrapper", *requires), needs, 3600,
                 ("build.gradle.kts", "buildSrc", "src", "native/compiler"), ("build/reports",), env=env, junit=junit, preserve=preserve)


PY = ("python", "-B")
SPIRV_TOOLS = ("spirv-as", "spirv-val", "spirv-dis", "spirv-opt")
BACKENDS = {
    "cpu": ("linux", "clang++", "opt"),
    "cuda": ("linux", "ptxas", "nvcc"),
    "webgpu": ("linux", "webgpu"),
    "spirv": ("spirv-as", "spirv-val"),
    "hlsl": ("dxc",),
}
SUITES = {
    "engine": Suite((*PY, "-m", "unittest", "discover", "-s", "dev/verification", "-t", ".")),
    "harness": Suite((*PY, "-m", "unittest", "discover", "-s", "dev/targets"),
                     ("linux", "slangc", "clang++", "opt", "prlimit", "webgpu", "lvp"),
                     env=(("WGSL_SLANGC", "{slangc}"), ("VK_DRIVER_FILES", "{lvp}"), ("VK_ICD_FILENAMES", "{lvp}")),
                     timeout=600, trusted=True),
    "metrics": Suite((*PY, "-m", "unittest", "dev.test_gpu_validation")),
    "ranges": Suite((*PY, "dev/renderdoc/test_ranges.py")),
    "workflow": Suite((*PY, "dev/check_workflow.py"), ("linux", "bash", "yaml")),
    "fast": gradle("fastCheck", junit=("fastTest/TEST-*ArtifactDetailsTest.xml",
                                       "fastTest/TEST-*DirectXInterfaceTest.xml", "fastTest/TEST-*CompiledBufferTest.xml")),
    "tasks": Suite((*PY, "dev/check_tasks.py"), ("linux", "java", "wrapper"), timeout=1200),
    "plugin": gradle(":buildSrc:test", "check", "buildPlugin", requires=("vcpkg", "cmake"),
                     preserve=("build/reports/tests", "build/test-results"),
                     env=(("SLANG_NATIVE_BUILD_TESTS", "1"),) + tuple((key, "1" if sys.platform == "linux" else "0") for key in (
                         "SLANG_REFLECTION_CONTRACT_TESTS", "SLANG_REFLECTION_BENCHMARK",
                         "SLANG_PACKING_BENCH", "SLANG_PACKING_EXHAUSTIVE"))),
    "output-tools": Suite((*PY, "-m", "dev.verification.output_tools", "{output}"),
                          ("linux", "java", "wrapper", "vcpkg", "slangc", *SPIRV_TOOLS, "glslangValidator",
                           "clang++", "opt", "dxc", "ptxas", "nvcc", "naga"), timeout=2400, trusted=True,
                          junit=("test/TEST-*ShaderCompilationTest.xml",), outputs=("strict.json",)),
    "compatibility": gradle("verifyPlugin", requires=("vcpkg", "cmake")),
    "msbuild": gradle(":test", "-x", "installTestDependencies", "--tests", "*MsBuildReflectionTest",
                      requires=("win32", "MSBuild"), needs=("plugin",), env=(("SLANG_MSBUILD_FIXTURE_TESTS", "1"),),
                      junit=("test/TEST-*MsBuildReflectionTest.xml",)),
    "mcp": gradle("test", "-PmcpSmokeTest=true", "-x", "installTestDependencies",
                  requires=("linux",), needs=("plugin",),
                  junit=("test/TEST-*McpCallsTest.xml", "test/TEST-*McpRegistrationTest.xml",
                         "test/TEST-*McpRouterVisibilityTest.xml")),
    "gpu": gradle("gpuTest"),
    "benchmark": gradle("benchmarkGpu", "--rerun", needs=("software",),
                        env=(("SLANG_RENDERDOC_CAPTURE", "{software}/frame.rdc"),
                             ("SLANG_RENDERDOC_EXTENDED", "{software}/extended.rdc"),
                             ("SLANG_RENDERDOC_FIXTURE", "{root}/dev/playground/renderdoc"),
                             ("SLANG_GPU_SOURCE", "{root}/dev/playground/renderdoc"),
                             ("SLANG_GPU_WORKSPACE", "1000"), ("VK_DRIVER_FILES", "{lvp}"),
                             ("VK_ICD_FILENAMES", "{lvp}")),
                        junit=("benchmarkGpu/TEST-*CaptureBenchmarkTest.xml", "benchmarkGpu/TEST-*GpuScaleTest.xml",
                               "benchmarkGpu/TEST-*ResourceBenchmarkTest.xml")),
    "sdk": Suite((*PY, "-m", "dev.verification.fixtures", "sdk", "{output}"),
                 ("linux", "slangc", "ptxas", "nvcc", "llvm-config", "upstream"), timeout=1200,
                 outputs=("assembly.json", "inputs.json"), trusted=True),
    "backend.replay": Suite((*PY, "-m", "dev.verification.fixtures", "replay", "{output}"),
                            ("linux", "java", "wrapper", "bundles"), timeout=2400, outputs=("matrix.md",),
                            junit=("fastTest/TEST-*RecordedTargetTest.xml",)),
    "stability": Suite((*PY, "dev/gpu_validation.py", "--tier", "medium", "--output", "{output}"),
                       ("java", "wrapper", "linux", "vcpkg", "cmake"), needs=("software",), timeout=2700,
                       env=(("SLANG_PREVIEW_COMPILER", "{slangc}"), ("SLANG_RENDERDOC_CAPTURE", "{software}/frame.rdc"),
                            ("SLANG_RENDERDOC_EXTENDED", "{software}/extended.rdc"),
                            ("SLANG_RENDERDOC_FIXTURE", "{root}/dev/playground/renderdoc"),
                            ("VK_DRIVER_FILES", "{lvp}"), ("VK_ICD_FILENAMES", "{lvp}")),
                       outputs=("report.json",), trusted=True),
    "software": Suite((*PY, "-m", "dev.verification.software", "{output}"),
                      ("linux", "lvp", "slangc", "renderdoccmd", "qrenderdoc", "vulkaninfo", "cmake", "ninja"),
                      env=(("SLANG_LVP_ICD", "{lvp}"),),
                      timeout=900, trusted=True, inputs=("dev/renderdoc", "dev/playground/renderdoc"),
                      outputs=("software.json", "frame.rdc", "extended.rdc", "frame.slang-gpu.tsv")),
    "software-ide": Suite((*PY, "-m", "dev.verification.software", "{output}", "--ide", "{software}"),
                          ("java", "wrapper", "git", "vkcube", "vcpkg", "cmake"), needs=("software",), outputs=("software.json",),
                          env=(("SLANG_LVP_ICD", "{lvp}"), ("SLANG_PREVIEW_COMPILER", "{slangc}"),
                               ("SLANG_RENDERDOC_VKCUBE", "{vkcube}")), timeout=2700, trusted=True,
                          junit=("renderDocTest/TEST-*CaptureImportActionTest.xml", "renderDocTest/TEST-*LivePreviewTest.xml",
                                 "renderDocTest/TEST-*CompilationDatabaseTest.xml", "renderDocTest/TEST-*CaptureWorkspaceTest.xml"),
                          inputs=("dev/renderdoc", "dev/playground/renderdoc", "src", "build.gradle.kts")),
    "capture": Suite((*PY, "dev/renderdoc/run.py", "--validate", "--extended"),
                     ("linux", "slangc", "renderdoccmd", "qrenderdoc", "cmake", "ninja"), timeout=900,
                     trusted=True),
    "renderdoc": gradle("renderDocTest", requires=("linux", "vcpkg", "cmake"), needs=("capture",),
                        env=(("SLANG_RENDERDOC_CAPTURE", "{root}/build/renderdoc/frame.rdc"),
                             ("SLANG_RENDERDOC_EXTENDED", "{root}/build/renderdoc/extended.rdc"),
                             ("SLANG_RENDERDOC_FIXTURE", "{root}/dev/playground/renderdoc"))),
    "windows-replay": gradle("windowsReplayTest", requires=("win32",)),
    "release-check": gradle("releaseCheck", requires=("vcpkg",)),
    "frontend": Suite((*PY, "-m", "dev.verification.frontend", "{slangc}", "{output}"),
                      ("linux", "slangc"), timeout=300, trusted=True, outputs=("report.json",)),
    "safety": Suite((*PY, "-m", "dev.verification.safety", "{slangc}", "{output}"),
                    ("linux", "slangc", "spirv-val", "spirv-as", "glslangValidator", "clang++", "opt", "dxc", "naga"),
                    needs=("frontend",), timeout=600, trusted=True, outputs=("report.json",)),
    "validation-benchmark": gradle("validationBenchmark", requires=("linux", "vcpkg", "cmake", "spirv-val", "naga"),
                                   junit=("validationBenchmark/TEST-*ValidationBenchmarkTest.xml",),
                                   preserve=("build/test-results/validationBenchmark",)),
    "reflection": Suite((*PY, "-m", "unittest", "dev.test_target_reflection"),
                        ("linux", "slangc", "spirv-dis", "spirv-opt", "spirv-val", "clang++"),
                        inputs=("dev/test_target_reflection.py", "dev/playground"), trusted=True),
    "specialized": Suite((*PY, "-m", "dev.targets.specialized", "--slangc", "{slangc}", "--output", "{output}"),
                         ("linux", "slangc", "clang++", "spirv-as", "spirv-val"),
                         inputs=("dev/targets",), outputs=("report.json",), trusted=True),
    "native": Suite((*PY, "-m", "dev.verification.fixtures", "collect", "{output}"),
                     ("slangc", *SPIRV_TOOLS), timeout=3000, trusted=True,
                    inputs=("dev/playground", "dev/targets"), outputs=("manifest.json",)),
    "extended": Suite((*PY, "-m", "dev.verification.fixtures", "extended", "{output}"),
                      ("linux", "slangc", *SPIRV_TOOLS, "clang++", "opt", "glslangValidator",
                       "webgpu", "ptxas", "nvcc", "lvp"),
                      env=(("VK_DRIVER_FILES", "{lvp}"), ("VK_ICD_FILENAMES", "{lvp}")),
                      timeout=3000, trusted=True, inputs=("dev/playground", "dev/targets"),
                      outputs=("manifest.json",)),
    **{"backend." + name: Suite((*PY, "-m", "dev.verification.backend", name, "{slangc}", "{output}"),
                               ("slangc", *requirements), timeout=600, trusted=True,
                               inputs=("dev/playground", "dev/targets"), outputs=("report.json",))
       for name, requirements in BACKENDS.items()},
    **{name: gradle(name) for name in STRESS},
}
HARNESS = ("engine", "harness", "metrics", "ranges")


def plan(names, suites=SUITES):
    ordered = []
    active, done = set(), set()

    def visit(name):
        if name in done:
            return
        if name in active:
            raise ValueError(f"dependency cycle at {name}")
        if name not in suites:
            raise ValueError(f"unknown suite: {name}")
        active.add(name)
        for dependency in suites[name].needs:
            visit(dependency)
        active.remove(name)
        done.add(name)
        ordered.append(name)

    for name in names:
        visit(name)
    return ordered


def discover():
    """Presence only. Suite preflights still own compatibility checks."""
    tools = {key: shutil.which(key) for key in (
        "java", "vcpkg", "bash", "jq", "MSBuild", "slangc", "spirv-val", "spirv-as",
        "spirv-opt", "spirv-dis", "glslangValidator", "dxc", "ptxas", "nvcc", "xcrun", "renderdoccmd", "prlimit", "vkcube",
        "clang++", "opt", "naga", "tint", "fxc", "llvm-config", "git", "cmake", "ninja", "qrenderdoc", "vulkaninfo",
    )}
    for key, variable, folder in (("java", "JAVA_HOME", "bin"), ("vcpkg", "VCPKG_ROOT", "")):
        if os.environ.get(variable):
            binary = Path(os.environ[variable]) / folder / (key + (".exe" if os.name == "nt" else ""))
            tools[key] = str(binary) if binary.is_file() else None
    if not os.environ.get("VCPKG_ROOT"):
        tools["vcpkg"] = None  # installTestDependencies requires the root as well as the binary.
    if os.environ.get("SLANGC"):
        tools["slangc"] = shutil.which(os.environ["SLANGC"])
    elif not tools["slangc"]:
        arch = {"amd64": "x64", "x86_64": "x64", "arm64": "arm64", "aarch64": "arm64"}.get(
            platform.machine().lower())
        system = {"darwin": "osx", "win32": "windows", "linux": "linux"}.get(sys.platform)
        directory = ROOT / "vcpkg_installed" / f"{arch}-{system}" / "tools/shader-slang"
        tools["slangc"] = shutil.which("slangc", path=str(directory))
    bundles = os.getenv("SLANG_TARGET_BUNDLES")
    tools["bundles"] = bundles if bundles and Path(bundles).is_dir() else None
    upstream = Path(os.getenv("SLANG_UPSTREAM", ROOT / ".ci/slang"))
    tools["upstream"] = str(upstream) if (upstream / "tests/reflection").is_dir() else None
    icds = [Path(os.environ["SLANG_LVP_ICD"])] if os.getenv("SLANG_LVP_ICD") else list(
        Path("/usr/share/vulkan/icd.d").glob("lvp*json"))
    tools["lvp"] = str(icds[0].resolve()) if len(icds) == 1 and icds[0].is_file() else None
    tools.update(wrapper=WRAPPER if (ROOT / WRAPPER).is_file() else None,
                 yaml="PyYAML" if find_spec("yaml") else None, python=sys.version.split()[0])
    for name in ("linux", "win32", "darwin"):
        tools[name] = name if sys.platform == name else None
    return tools
