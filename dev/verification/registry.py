"""Suite inventory. Keep publishing and hosted-only gates out of local execution."""

from dataclasses import dataclass, replace
from importlib.util import find_spec
import os
from pathlib import Path
import platform
import shutil
import sys

from dev.gpu_validation import SUITES as STRESS


ROOT = Path(__file__).resolve().parents[2]
WRAPPER = "gradlew.bat" if os.name == "nt" else "gradlew"


@dataclass(frozen=True)
class Suite:
    command: tuple[str, ...]
    requires: tuple[str, ...] = ()
    needs: tuple[str, ...] = ()
    timeout: int = 180
    inputs: tuple[str, ...] = ("dev",)
    outputs: tuple[str, ...] = ("diagnostic log",)
    trusted: bool = False


def gradle(*tasks, requires=(), needs=()):
    return Suite(("./" + WRAPPER, *tasks, "--stacktrace", "--console=plain"),
                 ("java", "wrapper", *requires), needs, 3600,
                 ("build.gradle.kts", "buildSrc", "src"), ("build/reports",))


PY = ("python", "-B")
BACKENDS = {
    "cpu": ("linux", "clang++", "opt"),
    "cuda": ("linux", "ptxas"),
    "webgpu": ("linux", "webgpu"),
    "spirv": ("spirv-as", "spirv-val"),
    "hlsl": ("dxc",),
}
SUITES = {
    "engine": Suite((*PY, "-m", "unittest", "discover", "-s", "dev/verification", "-t", ".")),
    "harness": Suite((*PY, "-m", "unittest", "discover", "-s", "dev/targets"), timeout=600),
    "metrics": Suite((*PY, "-m", "unittest", "dev.test_gpu_validation")),
    "ranges": Suite((*PY, "dev/renderdoc/test_ranges.py")),
    "workflow": Suite((*PY, "dev/check_workflow.py"), ("linux", "bash", "jq", "yaml")),
    "fast": gradle("fastCheck"),
    "tasks": Suite((*PY, "dev/check_tasks.py"), ("linux", "java", "wrapper"), timeout=1200),
    "plugin": gradle(":buildSrc:test", "check", "buildPlugin", requires=("vcpkg",)),
    "compatibility": gradle("verifyPlugin"),
    "msbuild": gradle(":test", "-x", "installTestDependencies", "--tests", "*MsBuildReflectionTest",
                      requires=("win32", "MSBuild"), needs=("plugin",)),
    "mcp": gradle("test", "-PmcpSmokeTest=true", "-x", "installTestDependencies",
                  requires=("linux",), needs=("plugin",)),
    "gpu": gradle("gpuTest"),
    "benchmark": gradle("benchmarkGpu"),
    "stability": Suite((*PY, "dev/gpu_validation.py", "--tier", "medium", "--suite", "gpuScaleTest",
                        "--suite", "gpuStressTest", "--suite", "gpuFaultTest", "--suite", "gpuSoakTest"),
                       ("java", "wrapper"), timeout=2700, outputs=("build/gpu-validation",)),
    "software": Suite((*PY, "-m", "dev.verification.software", "{output}"),
                      ("linux", "slangc", "renderdoccmd", "qrenderdoc", "vulkaninfo", "cmake", "ninja"),
                      timeout=900, trusted=True, inputs=("dev/renderdoc", "dev/playground/renderdoc"),
                      outputs=("software.json", "frame.rdc", "extended.rdc", "frame.slang-gpu.tsv")),
    "capture": Suite((*PY, "dev/renderdoc/run.py", "--validate", "--extended"),
                     ("linux", "slangc", "renderdoccmd", "qrenderdoc", "cmake", "ninja"), timeout=900,
                     trusted=True),
    "renderdoc": gradle("renderDocTest", requires=("linux",), needs=("capture",)),
    "windows-replay": gradle("windowsReplayTest", requires=("win32",)),
    "release-check": gradle("releaseCheck", requires=("vcpkg",)),
    "reflection": Suite((*PY, "-m", "unittest", "dev.test_target_reflection"),
                        ("linux", "slangc", "spirv-dis", "spirv-opt", "spirv-val", "clang++"),
                        inputs=("dev/test_target_reflection.py", "dev/playground"), trusted=True),
    "specialized": Suite((*PY, "-m", "dev.targets.specialized", "--slangc", "{slangc}", "--output", "{output}"),
                         ("linux", "slangc", "clang++", "spirv-as", "spirv-val"),
                         inputs=("dev/targets",), outputs=("report.json",), trusted=True),
    "native": Suite((*PY, "-m", "dev.targets.run", "--ci", "--slangc", "{slangc}", "--output", "{output}"),
                    ("slangc", "spirv-as", "spirv-val"), timeout=3000, trusted=True,
                    inputs=("dev/playground", "dev/targets"), outputs=("manifest.json",)),
    "extended": Suite((*PY, "-m", "dev.targets.run", "--ci", "--extended", "--slangc", "{slangc}",
                       "--output", "{output}"),
                      ("linux", "slangc", "spirv-as", "spirv-val", "clang++", "opt", "glslangValidator",
                       "webgpu", "ptxas"),
                      timeout=3000, trusted=True, inputs=("dev/playground", "dev/targets"),
                      outputs=("manifest.json",)),
    "runtime.cuda": Suite((*PY, "-m", "dev.verification.nvidia", "{output}"), ("slangc", "ptxas"),
                          timeout=600, trusted=True, inputs=("dev/targets/cuda/guarded.slang",
                                                             "dev/targets/cuda/readback.py"),
                          outputs=("result.json",)),
    "runtime.nvcc": Suite((*PY, "-m", "dev.verification.nvidia", "{output}", "--nvcc"),
                          ("slangc", "ptxas", "nvcc"), timeout=600, trusted=True,
                          inputs=("dev/targets/cuda",), outputs=("result.json",)),
    **{"backend." + name: Suite((*PY, "-m", "dev.verification.backend", name, "{slangc}", "{output}"),
                               ("slangc", *requirements), timeout=600, trusted=True,
                               inputs=("dev/playground", "dev/targets"), outputs=("report.json",))
       for name, requirements in BACKENDS.items()},
    **{name: gradle(name) for name in STRESS},
}
DEFAULT = ("engine", "harness", "metrics", "ranges")
SOFTWARE = SUITES["software"]
SUITES["software-ide"] = replace(SOFTWARE, command=(*SOFTWARE.command, "--ide"),
                                 requires=(*SOFTWARE.requires, "java", "wrapper", "git"),
                                 inputs=(*SOFTWARE.inputs, "src", "build.gradle.kts"), timeout=2700)

# Entries requiring a provider, trusted inputs or protected permissions. These are
# inventory records only. In particular, a local run cannot approve a release.
WORKFLOWS = {
    "build.yml": {
        "plan": "dev/ci_plan.py: exact-tree reuse and platform policy",
        "fast": ["fast", "tasks", "workflow"],
        "quality": "Qodana JVM Community, annotations and SARIF",
        "test": ["plugin", "msbuild", "mcp"],
        "verify": ["compatibility"],
        "candidate": "required status: jobs and distribution artifacts",
    },
    "performance.yml": {"benchmark": ["benchmark", "stability"], "software": ["software-ide"]},
    "release.yml": {
        "plan": "exact main revision, native replay, ZIP provenance and dry run",
        "replay": "trusted-replay report or capture + renderdoc",
        "publish": "protected main: dev/release.py and dev/prepare_release.py",
    },
    "target-validation.yml": {
        "harness": list(DEFAULT),
        "fixtures": "trusted run.py --ci, upstream, sdk_probe, SDK worker, specialized and reflection",
        "replay": "matrix, kotlin_replay and RecordedTargetTest",
    },
}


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
        "spirv-opt", "spirv-dis", "glslangValidator", "dxc", "ptxas", "nvcc", "xcrun", "renderdoccmd", "colab",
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
    tools.update(wrapper=WRAPPER if (ROOT / WRAPPER).is_file() else None,
                 yaml="PyYAML" if find_spec("yaml") else None, python=sys.version.split()[0])
    for name in ("linux", "win32", "darwin"):
        tools[name] = name if sys.platform == name else None
    return tools
