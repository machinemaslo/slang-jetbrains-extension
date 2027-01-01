"""Prepare local tool paths and restrict hosted native execution to approved jobs."""

import os
from pathlib import Path
import sys

from .catalog import SUITES, plan
from .model import ROOT
from .policy import PRE_MERGE
from .toolchains import environment, resolve


def command(suite, tools, output):
    paths = {**tools, "root": ROOT, "output": output}
    paths.update({name: output.parent / name for name in suite.needs})
    substitutions = {"{" + name + "}": str(path) for name, path in paths.items() if path}
    args = [substitutions.get(arg, arg) for arg in suite.command]
    capabilities = set(suite.requires)
    for name in suite.needs:
        if name in SUITES:
            capabilities.update(SUITES[name].requires)
    if "slangc" in capabilities:
        env = environment(tools)
    elif "vcpkg" in capabilities:
        env = environment({"vcpkg": tools.get("vcpkg")})
    else:
        env = os.environ.copy()
    env.update({key: value.format_map(paths) for key, value in suite.env})
    if sys.platform == "linux" and "SLANG_PREVIEW_COMPILER" in dict(suite.env):
        # The embedded Python process loads Slang by absolute path. Slang then
        # opens its downstream compiler by name, outside slangc's own RUNPATH.
        binary = Path(env["SLANG_PREVIEW_COMPILER"]).resolve()
        library = binary.with_name("libslang-compiler.so").resolve(strict=True)
        env["LD_LIBRARY_PATH"] = os.pathsep.join(filter(None, (str(library.parent), env.get("LD_LIBRARY_PATH"))))
    if args[0] == "python":
        args[0] = sys.executable
        if "webgpu" in suite.requires and tools["webgpu"] != sys.prefix:
            args[0] = str(Path(tools["webgpu"]) / "bin/python")
    else:
        args[0] = str(ROOT / args[0])
    return args, env


def prepare(names, tools, provider, *, check=None):
    order = plan(names)
    hosted = os.environ.get("GITHUB_ACTIONS") == "true"
    if provider == "github" and not hosted:
        raise ValueError("github runs inside Actions; use local to reproduce the job")
    if hosted and any(SUITES[name].trusted for name in order):
        event = os.environ.get("GITHUB_EVENT_NAME")
        ref = os.environ.get("GITHUB_REF")
        main = event in ("push", "workflow_dispatch", "schedule") and ref == "refs/heads/main"
        selected = PRE_MERGE.get(check)
        branch_backend = (event == "push" and ref == "refs/heads/revised-shader-analysis"
                          and selected and selected.job == "backends")
        isolated = (provider == "github" and os.getenv("RUNNER_ENVIRONMENT") == "github-hosted"
                    and (event in ("pull_request", "merge_group") or branch_backend)
                    and selected and selected.platform == sys.platform and order == plan(selected.suites))
        if not (main or isolated):
            raise ValueError("native execution requires trusted main or a complete GitHub-hosted check")
    requirements = {key for name in order for key in SUITES[name].requires}
    return resolve(tools, requirements)
