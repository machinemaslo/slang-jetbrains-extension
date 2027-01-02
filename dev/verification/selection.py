"""Explain potential reductions; CI still executes the full candidate policy."""

import subprocess

from .catalog import ROOT, SUITES, plan


def affected(paths):
    reasons = {}

    def include(suites, reason):
        for name in suites:
            reasons.setdefault(name, reason)

    for path in paths:
        if path == "README.md" or (path.startswith("dev/") and path.count("/") == 1 and path.endswith(".md")):
            include(("engine",), "documentation")
        elif path.startswith("dev/targets/cuda/") or path in (
                "dev/targets/cuda.py", "dev/verification/nvidia.py"):
            include(("engine", "harness", "backend.cuda", "sdk", "extended", "plugin", "output-tools", "backend.replay"),
                    "CUDA compilation and reflection")
        elif path.startswith(("dev/renderdoc/", "src/main/resources/renderdoc/")):
            include(("engine", "ranges", "software", "software-ide", "renderdoc", "windows-replay", "plugin",
                     "compatibility", "benchmark", "stability"),
                    "capture or replay")
        elif path.startswith(("dev/targets/", "dev/playground/renderdoc/", "dev/ci_targets/")):
            include(("engine", "harness", "reflection", "native", "extended", "specialized", "plugin",
                     "software", "software-ide", "renderdoc", "output-tools", "backend.replay", "benchmark",
                     "stability"), "shared backend input")
            include((name for name in SUITES if name.startswith("backend.")), "backend recipes")
        elif path.startswith(("src/main/kotlin/", "src/test/kotlin/")):
            include(("fast", "gpu", "plugin", "compatibility", "mcp", "msbuild"), "plugin or IDE tests")
            if any(part in path for part in ("/gpu/", "/build/", "/renderdoc/")):
                include(("benchmark", "stability", "frontend", "safety", "validation-benchmark",
                         "native", "extended", "software-ide", "renderdoc",
                         "output-tools", "backend.replay"),
                        "GPU or compiler integration")
        else:
            include(SUITES, "shared infrastructure or unclassified change")
            break
    if not reasons:
        include(SUITES, "no change information")
    return {name: reasons.get(name, "required dependency") for name in plan(reasons)}


def explain(base):
    commit = subprocess.check_output(["git", "rev-parse", "--verify", "--end-of-options", base + "^{commit}"],
                                     cwd=ROOT, text=True).strip()
    data = subprocess.check_output(["git", "diff", "--no-renames", "--name-only", "-z", commit, "--"], cwd=ROOT)
    paths = [p.decode("utf-8", "replace") for p in data.split(b"\0") if p]
    selected = affected(paths)
    print(f"### Selection preview: {len(selected)} of {len(SUITES)} suites for {len(paths)} changed files")
    print("Observation only. No required checks were skipped.\n")
    for name, reason in selected.items():
        print(f"- `{name}`: {reason}")
