"""Exercise workflow wiring, fork approval and protected release behavior."""

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from unittest.mock import patch
from zipfile import ZipFile

import yaml

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from dev.verification.policy import PRE_MERGE
from dev.verification.model import TRIPLETS
import ci_plan
import prepare_release
import release as launcher
from renderdoc.release import validate


jobs = yaml.safe_load(Path(".github/workflows/build.yml").read_text())["jobs"]
candidate = jobs["candidate"]
release_workflow = yaml.safe_load(Path(".github/workflows/release.yml").read_text())
release_jobs = release_workflow["jobs"]
publish = release_jobs["publish"]
assert set(release_jobs) == {"plan", "replay", "publish"}
assert set(publish["needs"]) == {"plan", "replay"} and "needs.replay.result == 'success'" in publish["if"]
assert "inputs.publish" in publish["if"] and "needs.plan.result == 'success'" in publish["if"]
assert release_workflow[True]["workflow_dispatch"]["inputs"]["publish"]["default"] is False
assert set(release_workflow[True]) == {"workflow_dispatch"}
assert publish["environment"] == "release" and release_jobs["replay"]["environment"] == "trusted-replay"
assert release_workflow["permissions"] == {"contents": "read", "actions": "read"}
assert all("permissions" not in release_jobs[job] for job in ("plan", "replay"))
assert "refs/heads/main" in release_jobs["replay"]["if"] and "refs/heads/main" in publish["if"]
assert set(candidate["needs"]) == {check.job for check in PRE_MERGE.values()}
assert candidate["if"] == "always()"
matrix = jobs["test"]["strategy"]["matrix"]["os"]
assert {f"plugin-{runner}" for runner in matrix} == {key for key, c in PRE_MERGE.items() if c.job == "test"}
assert all("if" not in jobs[job] for job in ("fast", "test", "quality", "verify"))
for job, filename in (("backends", "target-validation.yml"), ("performance", "performance.yml")):
    call = jobs[job]
    assert call["needs"] == "plan" and call["uses"] == f"./.github/workflows/{filename}"
    assert call["if"] == "github.event_name == 'pull_request' || github.event_name == 'merge_group'"
    workflow = yaml.safe_load(Path(call["uses"]).read_text())
    assert "workflow_call" in workflow[True] and "pull_request" not in workflow[True]
    assert workflow["permissions"] == {"contents": "read"} and "secrets" not in call
    if job == "backends":
        fixtures = workflow["jobs"]["fixtures"]["strategy"]["matrix"]["include"]
        assert {leg["triplet"] for leg in fixtures} == set(TRIPLETS.values())
        assert next(leg["os"] for leg in fixtures if leg["triplet"] == "x64-linux") == "ubuntu-24.04"
        scripts = [step.get("run", "") for step in workflow["jobs"]["fixtures"]["steps"]]
        assert any("provision dxc naga cuda --reviewed-cuda-license" in script for script in scripts)
assert publish["steps"][1]["with"]["run-id"] == "${{ needs.plan.outputs.run }}"


def scheduled_checks(job):
    matrix = job.get("strategy", {}).get("matrix", {})
    for step in job.get("steps", ()):
        if step.get("uses") == "./.github/actions/software-replay" and step.get("with", {}).get("stability") == "true":
            yield from scheduled_checks(yaml.safe_load(Path(step["uses"], "action.yml").read_text())["runs"])
        if step.get("uses") != "./.github/actions/run-check":
            continue
        key = step["with"]["check"]
        if "include" in matrix:
            for leg in matrix["include"]:
                yield key.replace("${{ matrix.triplet }}", leg["triplet"])
        elif "os" in matrix:
            for runner in matrix["os"]:
                yield key.replace("${{ matrix.os }}", runner)
        else:
            yield key


scheduled = []
for path in Path(".github/workflows").glob("*.yml"):
    for job in yaml.safe_load(path.read_text(encoding="utf-8"))["jobs"].values():
        scheduled.extend(scheduled_checks(job))
assert sorted(scheduled) == sorted(key for key, check in PRE_MERGE.items() if check.suites)


def run(script, **env):
    return subprocess.run(
        ["bash", "-eo", "pipefail", "-c", script],
        capture_output=True, text=True, env={"PATH": "/usr/bin:/bin", **env},
    )


gate, = [step for step in candidate["steps"] if "dev.verification gate" in step.get("run", "")]
assert gate["env"]["JOB_RESULTS"] == "${{ toJSON(needs) }}"
assert "if" not in gate and not gate.get("continue-on-error")
assert candidate["steps"][0]["if"] == "needs.plan.result != 'success'"
assert run(candidate["steps"][0]["run"]).returncode != 0

fork = jobs["plan"]["steps"][0]
assert "github.event.pull_request.head.repo.fork" in fork["if"]
for attempt, permission, allowed in (("1", "admin", False), ("2", "read", False), ("2", "triage", False),
                                     ("2", "write", True), ("2", "admin", True)):
    script = 'gh() { echo "$PERMISSION"; }\n' + fork["run"]
    assert (run(script, GITHUB_RUN_ATTEMPT=attempt, PERMISSION=permission).returncode == 0) == allowed


def must_abort(action):
    try:
        action()
    except SystemExit as error:
        assert error.code
        return
    raise AssertionError("Expected release to be blocked")


with patch.object(ci_plan, "find_build", return_value=None), patch.object(ci_plan, "require_main"), \
        patch.object(ci_plan, "require_backends"), \
        patch.object(ci_plan, "check_version"), patch.dict(os.environ, GITHUB_REF="refs/heads/main"):
    must_abort(lambda: ci_plan.plan("tree", "workflow_dispatch", "v0.1.3"))
    must_abort(lambda: ci_plan.plan("tree", "workflow_dispatch", ""))
    must_abort(lambda: ci_plan.plan("tree", "pull_request", "v0.1.3"))

with patch.object(ci_plan, "find_build", return_value={"run": "1", "artifact": "validated"}) as find, \
        patch.object(ci_plan, "require_main", return_value="abc"), patch.object(ci_plan, "require_backends") as backend, \
        patch.object(ci_plan, "check_version"), patch.dict(os.environ, GITHUB_REF="refs/heads/main"):
    assert ci_plan.plan("tree", "workflow_dispatch", "v0.1.3")["run"] == "1"
    find.assert_called_once_with("tree", "abc")
    backend.assert_called_once_with("abc")

native_run = dict(id=1, head_sha="abc", head_branch="main", event="push", conclusion="success",
                  head_repository={"id": 1}, repository={"id": 1}, html_url="test")
native_files = [dict(name=f"target-validation-{platform}-abc", expired=False, size_in_bytes=100)
                for platform in ("x64-linux", "x64-windows", "x64-osx")]
for change, files, outcome in (({}, native_files, "success"), ({"head_sha": "other"}, native_files, "success"),
                               ({"event": "pull_request"}, native_files, "success"),
                               ({}, native_files[:2], "success"), ({}, native_files, "skipped")):
    with patch.object(ci_plan, "api", side_effect=[{"workflow_runs": [{**native_run, **change}]},
                      {"artifacts": files}, {"jobs": [{"name": "replay", "conclusion": outcome}]}]):
        if change or len(files) != 3 or outcome != "success":
            must_abort(lambda: ci_plan.require_backends("abc"))
        else:
            ci_plan.require_backends("abc")

artifact = {"name": "validated-abc", "expired": False, "size_in_bytes": 100,
            "workflow_run": {"id": 123, "repository_id": 1, "head_repository_id": 1}}
build = {"event": "push", "head_branch": "main", "head_sha": "revision", "head_commit": {"tree_id": "abc"},
         "conclusion": "success", "path": ".github/workflows/build.yml", "html_url": "test"}
for item, source, allowed in (
    (artifact, build, True),
    ({**artifact, "expired": True}, build, False),
    ({**artifact, "workflow_run": {**artifact["workflow_run"], "head_repository_id": 2}}, build, False),
    (artifact, {**build, "conclusion": "failure"}, False),
    (artifact, {**build, "head_sha": "stale"}, False),
    (artifact, {**build, "head_commit": {"tree_id": "def"}}, False),
    (artifact, {**build, "event": "pull_request"}, False),
    (artifact, {**build, "head_branch": "other"}, False),
):
    with patch.object(ci_plan, "api", side_effect=[{"artifacts": [item]}, source]):
        assert bool(ci_plan.find_build("abc", "revision")) == allowed

for tags, releases, versions in (([{"ref": "refs/tags/v0.1.3"}], "", []), ([], "v0.1.3", []), ([], "", ["0.1.3"])):
    with patch.object(launcher, "require_main"), patch.object(launcher, "version", return_value="0.1.3"), \
            patch.object(launcher, "output", side_effect=["", releases]), patch.object(launcher, "api", return_value=tags), \
            patch.object(launcher, "marketplace_versions", return_value=versions), patch.object(subprocess, "run") as process:
        must_abort(lambda: launcher.launch(True))
        process.assert_not_called()

report = {"sha": "abc", "time": int(time.time()), "failed": [],
          "passed": ["readsStandalonePlaygroundCapture(Path)", "editingOnlyTheExtendedFramePreservesTheBasicCapture(Path)"]}
validate(report, "abc")
with patch.object(launcher, "api", side_effect=[{"variables": []},
                  {"variables": [{"name": "REPLAY_REPORT", "value": json.dumps(report)}]}]), \
        patch.object(subprocess, "run") as process:
    launcher.ensure_replay("abc")
    process.assert_not_called()
for mode in ("GPU_RUNNER", "SOFTWARE_REPLAY"):
    with patch.object(launcher, "api", return_value={"variables": [{"name": mode, "value": "enabled"}]}), \
            patch.object(subprocess, "run") as process:
        launcher.ensure_replay("abc")
        process.assert_not_called()
for change in ({"sha": "def"}, {"time": 0}, {"failed": ["test"]}, {"passed": []},
               {"skipped": report["passed"]}, {"failed": None}, {"time": int(time.time()) + 3600}):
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
    with patch.dict(os.environ, GITHUB_RUN_ID="123", GITHUB_SHA="abc", GITHUB_REPOSITORY="example/plugin"):
        prepare_release.record(Path("verified"))
    preflight = release_jobs["plan"]["steps"][-1]["run"].replace("dev/prepare_release.py", '"$ROOT/dev/prepare_release.py"')
    env = dict(ROOT=str(root), GITHUB_REPOSITORY="example/plugin", GITHUB_SHA="abc", SOURCE_RUN="123")
    result = run(preflight, **env, TAG="v0.1.3", GITHUB_OUTPUT="outputs", GITHUB_STEP_SUMMARY="summary")
    assert result.returncode == 0, result
    approved = Path("outputs").read_text().strip().removeprefix("digest=")
    assert approved == Path("summary").read_text().split()[0] and len(approved) == 64
    cli = """
    python3() {
      if [[ "$1" == dev/release.py ]]; then
        [[ "$2" == --check && "$3" == "$TAG" ]]
      else
        command python3 "$@"
      fi
    }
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
        result = run(cli + script, **env, TAG=tag, REVISION=revision, APPROVED_DIGEST=approved)
        assert (result.returncode == 0) == allowed and ("tag-created" in result.stdout) == allowed, result
        assert ("draft-created" in result.stdout) == allowed
    assert Path("slang-v0.1.3.zip").read_bytes() == Path("verified/plugin.zip").read_bytes()
    for field in ("sha", "run", "repository", "sha256"):
        metadata = Path("verified/provenance.json")
        original = metadata.read_text()
        metadata.write_text(json.dumps({**json.loads(original), field: "wrong"}))
        result = run(cli + script, **env, TAG="v0.1.3", REVISION="abc", APPROVED_DIGEST=approved)
        assert result.returncode != 0 and "tag-created" not in result.stdout
        metadata.write_text(original)
    with ZipFile("verified/plugin.zip", "a") as archive:
        archive.writestr("extra", "replacement")
    with patch.dict(os.environ, **env, GITHUB_RUN_ID="123"):
        prepare_release.record(Path("verified"))
    result = run(cli + script, **env, TAG="v0.1.3", REVISION="abc", APPROVED_DIGEST=approved)
    assert result.returncode != 0 and "tag-created" not in result.stdout
    os.chdir(root)
print("Candidate and publication gates OK")
