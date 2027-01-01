"""Run from the checkout root with python -m dev.verification."""

import argparse
from dataclasses import asdict
import json
import os
from pathlib import Path
import subprocess
import sys
from zipfile import BadZipFile

from .engine import OUTPUT, run
from .report import summary
from .providers import prepare
from .catalog import SUITES, discover, plan
from .policy import PRE_MERGE, local_suites
from . import coverage, toolchains


def replay(paths):
    from dev.targets import replay as evidence

    for path in paths:
        manifest = evidence.verify(path)
        common = manifest["probes"]["common"]
        print(path, manifest["platform"], ascii(manifest["compilerVersion"]),
              len(manifest["artifacts"]), "files consistent (offline replay)")
        for name, probe in common.get("backendProbes", {}).items():
            status = probe["runtime"]["status"]
            if name == "cuda" and status == "passed":
                status += " (reported only; no raw readback)"
            print(f"  {name}: validation={probe['validation']['status']} runtime={status}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("doctor", help="show detected tools without installing anything")
    setup = commands.add_parser("provision", help="install pinned tools in a private user cache")
    setup.add_argument("packages", nargs="*", metavar="PACKAGE", help=", ".join(toolchains.PACKAGES))
    setup.add_argument("--reviewed-cuda-license", action="store_true",
                       help="confirm you have reviewed and accepted NVIDIA's terms before requesting CUDA")
    commands.add_parser("list", help="inventory suites and candidate checks").add_argument("--json", action="store_true")
    candidate = commands.add_parser("gate", help="evaluate current-run candidate reports")
    candidate.add_argument("directory", type=Path)
    candidate.add_argument("inventory", type=Path)
    for action in ("plan", "run"):
        cmd = commands.add_parser(action)
        cmd.add_argument("suites", nargs="*")
        cmd.add_argument("--check", choices=[k for k, v in PRE_MERGE.items() if v.suites])
        cmd.add_argument("--target", choices=coverage.TARGETS, help="reproduce the target's native checks")
        cmd.add_argument("--provider", choices=("local", "github"),
                         default="github" if os.environ.get("GITHUB_ACTIONS") == "true" else "local")
        if action == "plan":
            cmd.add_argument("--base", help="preview impact of tracked changes since a Git revision")
    commands.add_parser("report", help="last local verification run")
    commands.add_parser("replay", help="check unpacked evidence directories offline").add_argument(
        "paths", type=Path, nargs="+")
    args = parser.parse_args()
    try:
        if args.action == "gate":
            from .gate import gate
            return gate(args.directory, args.inventory)
        if args.action in ("run", "plan"):
            coverage.check_registry()
            if args.target:
                if args.check or args.suites or getattr(args, "base", None):
                    parser.error("--target cannot be combined with --check, --base or suite names")
                args.suites = coverage.focused(args.target)
            elif args.check:
                check = PRE_MERGE[args.check]
                if args.suites or getattr(args, "base", None):
                    parser.error("--check selects a complete job; omit suite names and --base")
                if args.action == "run" and sys.platform != check.platform:
                    parser.error(f"{args.check} requires {check.platform}")
                args.suites = check.suites
            args.suites = args.suites or local_suites()
            if sys.platform == "linux" and not args.check:
                args.suites = ["extended" if name == "native" else name for name in args.suites]
        if args.action == "provision":
            if not args.packages:
                args.packages = ["slang", "vcpkg", "validators"]
                if sys.platform == "linux":
                    args.packages.extend(["dxc", "webgpu", "renderdoc", "naga", "cuda"])
            if set(args.packages) - set(toolchains.PACKAGES):
                parser.error("available packages: " + ", ".join(toolchains.PACKAGES))
            if "cuda" in args.packages and not args.reviewed_cuda_license:
                parser.error("review NVIDIA's license first; no automatic acceptance")
            for name in dict.fromkeys(args.packages):
                toolchains.provision(name)
        elif args.action == "replay":
            replay(args.paths)
        elif args.action == "report":
            print(summary(json.loads((OUTPUT / "results.json").read_text(encoding="utf-8"))))
        elif args.action == "doctor":
            for name, value in discover().items():
                print(f"{name}: {value or 'unavailable'}")
            print("cache:", toolchains.cache())
            for name in toolchains.PACKAGES:
                try:
                    print(f"managed {name}:", toolchains.installed(name) or "not installed")
                except ValueError as error:
                    print(error)
        elif args.action == "list" and args.json:
            plan(SUITES)
            print(json.dumps({"default": local_suites(), "checks": {k: asdict(c) for k, c in PRE_MERGE.items()},
                              "targets": {os_name: coverage.contracts(os_name) for os_name in coverage.TRIPLETS},
                              "suites": {name: asdict(s) for name, s in SUITES.items()}}, indent=2))
        elif args.action == "plan" and args.base:
            from .selection import explain
            explain(args.base)
        elif args.action == "run":
            tools = prepare(args.suites, discover(), args.provider, check=args.check)
            result = run(args.suites, tools, provider=args.provider)
            if args.provider == "local":
                print(summary(result))
            if args.provider == "github" and os.getenv("GITHUB_STEP_SUMMARY"):
                with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
                    stream.write(summary(result, hosted=True))
            if args.check and args.provider == "github" and os.getenv("GITHUB_OUTPUT"):
                with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as stream:
                    for name, row in result["results"].items():
                        if "output" in row:
                            print(f"{name}={OUTPUT / row['output']}", file=stream)
            print(OUTPUT / "summary.md")
            return {"passed": 0, "cancelled": 130}.get(result["status"], 1)
        else:
            if args.action == "list":
                print("Candidate checks (plan or run with --check NAME):")
                for key, check in PRE_MERGE.items():
                    print(f"  {key} ({check.platform}): {', '.join(check.suites) or 'Actions only'}")
                print("\nSuites:")
            tools = discover() if args.action == "list" else prepare(
                args.suites, discover(), args.provider, check=args.check)
            for name in plan(SUITES if args.action == "list" else args.suites):
                suite = SUITES[name]
                missing = [k for k in suite.requires if not tools.get(k)]
                print(f"{name}: {' '.join(suite.command)}")
                if suite.needs:
                    print("  after:", *suite.needs)
                if missing:
                    print("  requires:", *missing)
    except (OSError, ValueError, RecursionError, subprocess.SubprocessError, BadZipFile) as error:
        parser.error(str(error))
    return 0


if __name__ == "__main__":
    sys.exit(main())
