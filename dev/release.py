"""Release preflight shared by the IDE launcher and the protected GitHub workflow."""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from urllib.request import urlopen


def output(*args):
    return subprocess.check_output(args, text=True).strip()


def api(path):
    return json.loads(output("gh", "api", f"repos/{{owner}}/{{repo}}/{path}"))


def version():
    match = re.search(r'^version\s*=\s*"(\d+\.\d+\.\d+)"\s*$', Path("build.gradle.kts").read_text(), re.M)
    if not match:
        raise SystemExit("Expected a numeric MAJOR.MINOR.PATCH version in build.gradle.kts")
    return match[1]


def marketplace_versions():
    page = 1
    while True:
        with urlopen(f"https://plugins.jetbrains.com/api/plugins/34360/updates?size=20&page={page}", timeout=20) as reply:
            updates = json.load(reply)
        if not updates:
            return
        for update in updates:
            yield update["version"]
        page += 1


def check_version(tag):
    current = version()
    if tag != f"v{current}":
        raise SystemExit(f"Requested {tag}, but build.gradle.kts specifies v{current}")
    tags = api(f"git/matching-refs/tags/{tag}") + api(f"git/matching-refs/tags/{current}")
    releases = output("gh", "api", "--paginate", "repos/{owner}/{repo}/releases?per_page=100",
                      "--jq", ".[].tag_name").splitlines()
    if any(row["ref"] in (f"refs/tags/{tag}", f"refs/tags/{current}") for row in tags) or {tag, current}.intersection(releases):
        raise SystemExit(f"{tag} already has a GitHub tag, release or draft. Check build.gradle.kts.")
    if current in marketplace_versions():
        raise SystemExit(f"{current} is already on JetBrains Marketplace. Update build.gradle.kts first.")


def require_main():
    sha = output("git", "rev-parse", "HEAD")
    if sha != api("commits/main")["sha"]:
        raise SystemExit("HEAD must match the current GitHub main commit")
    return sha


def ensure_replay(sha):
    from renderdoc.release import validate

    variables = api("actions/variables?per_page=100")["variables"]
    if any(item["name"] == "GPU_RUNNER" and item["value"] == "enabled" for item in variables):
        print("The dedicated GPU runner will record replay in Actions.")
        return
    if any(item["name"] == "SOFTWARE_REPLAY" and item["value"] == "enabled" for item in variables):
        print("The hosted Linux runner will verify both captures and IntelliJ replay on Mesa.")
        return
    for item in api("environments/trusted-replay/variables?per_page=100")["variables"]:
        if item["name"] == "REPLAY_REPORT":
            try:
                validate(json.loads(item["value"]), sha)
            except (ValueError, KeyError, TypeError):
                break
            print(f"Reusing trusted GPU replay for {sha}.")
            return

    # Keep local edits, the index and sandbox outside the checkout used to record evidence.
    root = Path.cwd()
    with tempfile.TemporaryDirectory(prefix="slang-release-") as temp:
        checkout = Path(temp) / "source"
        subprocess.run(["git", "clone", "--quiet", "--shared", "--no-checkout", ".", checkout], check=True)
        subprocess.run(["git", "checkout", "--quiet", "--detach", sha], cwd=checkout, check=True)
        sdk = root / "build/renderdoc/sdk"
        if sdk.is_dir():
            (checkout / "build/renderdoc").mkdir(parents=True, exist_ok=True)
            (checkout / "build/renderdoc/sdk").symlink_to(sdk, target_is_directory=True)
        tools = root / "vcpkg_installed/x64-linux/tools/shader-slang"
        env = dict(os.environ, PATH=f"{tools}{os.pathsep}{os.environ['PATH']}",
                   GH_REPO=output("gh", "repo", "view", "--json", "nameWithOwner", "--jq", ".nameWithOwner"))
        subprocess.run([sys.executable, "dev/renderdoc/release.py"], cwd=checkout, env=env, check=True)


def launch(marketplace):
    from ci_plan import find_build, require_backends

    sha = require_main()
    tag = "v" + version()
    if output("git", "diff", "--name-only", "HEAD", "--", "build.gradle.kts"):
        raise SystemExit("Merge the version change in build.gradle.kts before releasing")
    check_version(tag)
    tree = output("git", "rev-parse", "HEAD^{tree}")
    if not find_build(tree, main_only=True, revision=sha):
        raise SystemExit("Run Verify changes on the current main revision first.")
    require_backends(sha)
    print(f"Preparing {tag} from {sha} (Marketplace: {marketplace})", flush=True)
    ensure_replay(sha)
    if require_main() != sha:
        raise SystemExit("main changed during replay")
    check_version(tag)
    subprocess.run(["gh", "workflow", "run", "release.yml", "--ref", "main", "-f", "publish=true", "-f", f"release_tag={tag}",
                    "-f", f"marketplace={str(marketplace).lower()}"], check=True)
    print("Review the GitHub Actions run and approve the release deployment to publish.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", metavar="TAG")
    mode.add_argument("--launch", action="store_true")
    parser.add_argument("--marketplace", action="store_true")
    args = parser.parse_args()
    if args.launch:
        launch(args.marketplace)
    else:
        require_main()
        check_version(args.check)
        from ci_plan import require_backends
        require_backends(os.environ["GITHUB_SHA"])
