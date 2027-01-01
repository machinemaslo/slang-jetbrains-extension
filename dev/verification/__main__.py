"""Run from the checkout root with python -m dev.verification."""

import argparse
from dataclasses import asdict
import json
import os
from pathlib import Path
import subprocess
import sys
from zipfile import BadZipFile

from .engine import OUTPUT, run, summary
from .providers import prepare
from .registry import DEFAULT, SUITES, WORKFLOWS, discover, plan
from . import toolchains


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
    setup.add_argument("packages", nargs="+", choices=toolchains.PACKAGES)
    setup.add_argument("--reviewed-cuda-license", action="store_true",
                       help="confirm you have reviewed and accepted NVIDIA's terms before requesting CUDA")
    commands.add_parser("notebook", help="prepare a CUDA notebook from fresh local PTX")
    cuda = commands.add_parser("replay-cuda", help="verify a guarded CUDA run or notebook response")
    cuda.add_argument("directory", type=Path)
    cuda.add_argument("--response", type=Path, help="text file containing the SLANG_CUDA_RESULT line")
    commands.add_parser("list", help="inventory suites and workflows").add_argument("--json", action="store_true")
    for action in ("plan", "run"):
        cmd = commands.add_parser(action)
        cmd.add_argument("suites", nargs="*", default=DEFAULT)
        cmd.add_argument("--provider", choices=("local", "github", "colab"),
                         default="github" if os.environ.get("GITHUB_ACTIONS") == "true" else "local")
        cmd.add_argument("--session", help="existing free Colab session name")
        if action == "plan":
            cmd.add_argument("--base", help="preview impact of tracked changes since a Git revision")
    commands.add_parser("report", help="last local verification run")
    commands.add_parser("replay", help="check unpacked evidence directories offline").add_argument(
        "paths", type=Path, nargs="+")
    args = parser.parse_args()
    try:
        if args.action == "provision":
            if "cuda" in args.packages and not args.reviewed_cuda_license:
                parser.error("review NVIDIA's license first; no automatic acceptance")
            for name in dict.fromkeys(args.packages):
                toolchains.provision(name)
        elif args.action == "notebook":
            from .nvidia import notebook
            tools = prepare(["runtime.cuda"], discover(), "local")
            if not tools.get("slangc") or not tools.get("ptxas"):
                parser.error("notebook generation requires Slang and ptxas")
            notebook(OUTPUT, tools)
        elif args.action == "replay-cuda":
            from .nvidia import replay as replay_cuda
            response = None
            if args.response:
                with args.response.open(encoding="utf-8") as stream:
                    response = stream.read(8193)
                if len(response) > 8192:
                    parser.error("oversized response")
            result = replay_cuda(args.directory, response)
            print(result["identity"]["producer"], "guarded CUDA", result["status"])
            return int(result["status"] != "passed")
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
            print(json.dumps({"default": DEFAULT, "workflows": WORKFLOWS,
                              "suites": {name: asdict(s) for name, s in SUITES.items()}}, indent=2))
        elif args.action == "plan" and args.base:
            from .selection import explain
            explain(args.base)
        elif args.action == "run":
            tools = prepare(args.suites, discover(), args.provider, args.session, execute=True)
            result = run(args.suites, tools, provider=args.provider, session=args.session)
            if args.provider == "github" and os.getenv("GITHUB_STEP_SUMMARY"):
                with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
                    stream.write(summary(result, hosted=True))
            print(OUTPUT / "summary.md")
            return {"passed": 0, "cancelled": 130}.get(result["status"], 1)
        else:
            tools = discover() if args.action == "list" else prepare(
                args.suites, discover(), args.provider, args.session)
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
