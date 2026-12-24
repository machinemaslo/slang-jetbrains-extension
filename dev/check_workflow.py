"""Exercise the actual Bash gates in build.yml with local job results and a fake GitHub CLI."""

import json
from pathlib import Path
import subprocess

import yaml


jobs = yaml.safe_load(Path(".github/workflows/build.yml").read_text())["jobs"]
candidate = jobs["candidate"]
publish = jobs["publish"]
assert publish["needs"] == "candidate" and "needs.candidate.result == 'success'" in publish["if"]
assert "refs/heads/main" in jobs["replay"]["if"] and "refs/heads/main" in publish["if"]
assert set(candidate["needs"]) == {"fast", "test", "verify", "quality", "benchmark", "replay"}


def run(script, **env):
    return subprocess.run(
        ["bash", "-eo", "pipefail", "-c", script],
        capture_output=True, text=True, env={"PATH": "/usr/bin:/bin", **env},
    )


def check(event, tag="", extra=()):
    required = ("fast", "test", "verify", "quality", *extra)
    results = {job: {"result": "success" if job in required else "skipped"} for job in candidate["needs"]}

    def passes(rows, ref="refs/heads/main"):
        result = run(candidate["steps"][0]["run"], RESULTS=json.dumps(rows),
                     GITHUB_EVENT_NAME=event, GITHUB_REF=ref, PUBLISH_DRAFT=tag)
        return result.returncode == 0

    assert passes(results), event
    for job in required:
        assert not passes({key: value for key, value in results.items() if key != job}), (event, job)
        for outcome in ("cancelled", "skipped", "failure"):
            assert not passes({**results, job: {"result": outcome}}), (event, job, outcome)
    if tag:
        assert not passes(results, "refs/heads/feature")

    artifacts = ["fast", "plugin-verifier-IDEA", "qodana", "integration-tests-ubuntu-latest",
                 "integration-tests-windows-latest"]
    for os_name in ("ubuntu-latest", "windows-latest", "macos-latest"):
        artifacts.extend((f"tests-{os_name}", f"plugin-distribution-{os_name}"))
    if "replay" in extra:
        artifacts.append("replay")
    if "benchmark" in extra:
        artifacts.append("benchmarks")

    def reports_pass(stale=None):
        names = "\n".join(f"{name}-{'def' if name == stale else 'abc'}" for name in artifacts)
        cli = 'gh() { [[ "$3" == repos/example/plugin/actions/runs/42/artifacts ]] && echo "$ARTIFACTS"; }\n'
        return run(cli + candidate["steps"][1]["run"], GITHUB_REPOSITORY="example/plugin", GITHUB_RUN_ID="42",
                   GITHUB_EVENT_NAME=event, PUBLISH_DRAFT=tag, ARTIFACTS=names, GITHUB_SHA="abc").returncode == 0

    assert reports_pass(), event
    for name in artifacts:
        assert not reports_pass(name), (event, name)


for trigger in ("pull_request", "merge_group", "push", "workflow_dispatch"):
    check(trigger)
check("schedule", extra=("benchmark", "replay"))
check("workflow_dispatch", tag="v1", extra=("replay",))

fake_cli = """
gh() {
  case "$1 $2" in
    'release view') echo "$DRAFT" ;;
    'api repos/example/plugin/commits/refs/tags/v1') echo "$REVISION" ;;
    'release edit') [[ "$3" == v1 && "$6" == --draft=false ]] && echo published ;;
    *) return 1 ;;
  esac
}
"""
for tag, draft, revision, allowed in (
    ("v1", True, "abc", True),
    ("v1", True, "def", False),
    ("v1", False, "abc", False),
    ("v2", True, "abc", False),
    ("--help", True, "abc", False),
):
    result = run(fake_cli + publish["steps"][0]["run"], GITHUB_REPOSITORY="example/plugin", GITHUB_SHA="abc",
                 TAG=tag, DRAFT=json.dumps({"isDraft": draft, "tagName": "v1"}), REVISION=revision)
    assert (result.returncode == 0) == allowed and ("published" in result.stdout) == allowed, result
print("Candidate and draft publication gates OK")
