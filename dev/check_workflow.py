"""Exercise the actual Bash gates in build.yml with local job results and a fake GitHub CLI."""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import time
from zipfile import ZipFile

import yaml
from renderdoc.release import validate


jobs = yaml.safe_load(Path(".github/workflows/build.yml").read_text())["jobs"]
candidate = jobs["candidate"]
publish = jobs["publish"]
assert publish["needs"] == "candidate" and "needs.candidate.result == 'success'" in publish["if"]
assert "refs/heads/main" in jobs["replay"]["if"] and "refs/heads/main" in publish["if"]
assert set(candidate["needs"]) == {"fast", "test", "verify", "quality", "benchmark", "replay"}
matrix = jobs["test"]["strategy"]["matrix"]["os"]
condition = candidate["steps"][1]["env"]["SKIP_MACOS"].removeprefix("${{ ").removesuffix(" }}")
assert condition in matrix and "github.event_name == 'pull_request'" in condition and "'skip-macos'" in condition
assert """&& '["ubuntu-latest","windows-latest"]' || '["ubuntu-latest","windows-latest","macos-latest"]'""" in matrix


def run(script, **env):
    return subprocess.run(
        ["bash", "-eo", "pipefail", "-c", script],
        capture_output=True, text=True, env={"PATH": "/usr/bin:/bin", **env},
    )


def check(event, tag="", extra=(), skip_macos=False):
    required = ("fast", "test", "verify", "quality", *extra)
    results = {job: {"result": "success" if job in required else "skipped"} for job in candidate["needs"]}

    def passes(rows, ref="refs/heads/main"):
        result = run(candidate["steps"][0]["run"], RESULTS=json.dumps(rows),
                     GITHUB_EVENT_NAME=event, GITHUB_REF=ref, RELEASE_TAG=tag)
        return result.returncode == 0

    assert passes(results), event
    for job in required:
        assert not passes({key: value for key, value in results.items() if key != job}), (event, job)
        for outcome in ("cancelled", "skipped", "failure"):
            assert not passes({**results, job: {"result": outcome}}), (event, job, outcome)
    if tag:
        assert not passes(results, "refs/heads/feature")

    artifacts = ["fast", "plugin-verifier-IDEA", "verified-plugin", "qodana", "integration-tests-ubuntu-latest",
                 "integration-tests-windows-latest"]
    for os_name in ("ubuntu-latest", "windows-latest", "macos-latest"):
        if os_name == "macos-latest" and skip_macos and event == "pull_request":
            continue
        artifacts.extend((f"tests-{os_name}", f"plugin-distribution-{os_name}"))
    if "replay" in extra:
        artifacts.append("replay")
    if "benchmark" in extra:
        artifacts.append("benchmarks")

    def reports_pass(stale=None):
        names = "\n".join(f"{name}-{'def' if name == stale else 'abc'}" for name in artifacts)
        cli = 'gh() { [[ "$3" == repos/example/plugin/actions/runs/42/artifacts ]] && echo "$ARTIFACTS"; }\n'
        return run(cli + candidate["steps"][1]["run"], GITHUB_REPOSITORY="example/plugin", GITHUB_RUN_ID="42",
                   GITHUB_EVENT_NAME=event, RELEASE_TAG=tag, SKIP_MACOS=str(skip_macos).lower(),
                   ARTIFACTS=names, GITHUB_SHA="abc").returncode == 0

    assert reports_pass(), event
    for name in artifacts:
        assert not reports_pass(name), (event, name)


for trigger in ("pull_request", "merge_group", "push", "workflow_dispatch"):
    check(trigger)
check("schedule", extra=("benchmark", "replay"))
check("pull_request", skip_macos=True)
check("workflow_dispatch", tag="v0.1.3", extra=("replay",), skip_macos=True)

report = {"sha": "abc", "time": int(time.time()), "failed": [],
          "passed": ["readsStandalonePlaygroundCapture(Path)", "editingOnlyTheExtendedFramePreservesTheBasicCapture(Path)"]}
validate(report, "abc")
for change in ({"sha": "def"}, {"time": 0}, {"failed": ["test"]}, {"passed": []}):
    try:
        validate({**report, **change}, "abc")
    except ValueError:
        continue
    raise AssertionError(change)

assert publish["environment"] == "release" and "workflow_dispatch" in publish["if"]
credentials, draft, submit, release = publish["steps"][-4:]
assert submit["if"] == credentials["if"] == "inputs.marketplace"
assert run(credentials["run"]).returncode != 0
assert "--generate-notes" in draft["run"] and "--draft" in draft["run"]
assert "--draft=false" in release["run"]
assert 'file=@slang-$TAG.zip' in submit["run"] and '"slang-$TAG.zip"' in draft["run"]
assert run("curl() { return 22; }\n" + submit["run"], MARKETPLACE_TOKEN="test").returncode != 0

# Use a synthetic nested plugin archive so a mismatched tag cannot reach the first write.
with tempfile.TemporaryDirectory() as work:
    root = Path.cwd()
    os.chdir(work)
    Path("verified").mkdir()
    with ZipFile("plugin.jar", "w") as jar:
        jar.writestr("META-INF/plugin.xml", "<idea-plugin><id>slanglsp_r</id><version>0.1.3</version></idea-plugin>")
    with ZipFile("verified/plugin.zip", "w") as archive:
        archive.write("plugin.jar")
    cli = """
    gh() {
      case "$1 $2" in
        'api repos/example/plugin/commits/main') echo "$REVISION" ;;
        'api -X') echo tag-created ;;
        'release create') echo draft-created ;;
        *) return 1 ;;
      esac
    }
    """
    for tag, revision, allowed in (("v0.1.3", "abc", True), ("v0.1.4", "abc", False),
                                   ("v0.1.3", "def", False), ("--help", "abc", False)):
        script = draft["run"].replace("dev/prepare_release.py", '"$ROOT/dev/prepare_release.py"')
        result = run(cli + script, ROOT=str(root), GITHUB_REPOSITORY="example/plugin", GITHUB_SHA="abc",
                     TAG=tag, REVISION=revision)
        assert (result.returncode == 0) == allowed and ("tag-created" in result.stdout) == allowed, result
        assert ("draft-created" in result.stdout) == allowed
    assert Path("slang-v0.1.3.zip").read_bytes() == Path("verified/plugin.zip").read_bytes()
    os.chdir(root)
print("Candidate and publication gates OK")
