"""Reuse exact-tree PR checks. Only fresh main builds can produce release ZIPs."""

import json
import os
from pathlib import Path

from release import api, check_version, output, require_main


systems = ["ubuntu-latest", "windows-latest", "macos-latest"]


def find_build(tree, *, main_only=False, partial=False, revision=None):
    name = f"validated-{'no-macos-' if partial else ''}{tree}"
    for artifact in api(f"actions/artifacts?name={name}&per_page=100")["artifacts"]:
        if artifact["name"] != name or artifact["expired"] or not artifact["size_in_bytes"]:
            continue
        source = artifact["workflow_run"]
        if source["head_repository_id"] != source["repository_id"]:
            continue
        run = api(f"actions/runs/{source['id']}")
        if run["path"] != ".github/workflows/build.yml" or run["conclusion"] != "success":
            continue
        if revision and run.get("head_sha") != revision:
            continue
        if run["event"] in ("push", "workflow_dispatch"):
            if run["head_branch"] != "main" or run["head_commit"]["tree_id"] != tree:
                continue
        elif not main_only and run["event"] in ("pull_request", "merge_group"):
            # A PR's head SHA can differ from the merge revision checked out by Actions.
            if run["head_commit"]["tree_id"] != tree:
                continue
        else:
            continue
        print(f"Reusing {name} from {run['html_url']}")
        return {"run": str(source["id"]), "artifact": name}
    return None


def require_backends(sha):
    runs = api(f"actions/workflows/target-validation.yml/runs?head_sha={sha}&status=success&per_page=100")
    for run in runs["workflow_runs"]:
        if (run["head_sha"] != sha or run["head_branch"] != "main" or run["conclusion"] != "success"
                or run["event"] not in ("push", "workflow_dispatch", "schedule")
                or run["head_repository"]["id"] != run["repository"]["id"]):
            continue
        artifacts = api(f"actions/runs/{run['id']}/artifacts?per_page=100")["artifacts"]
        names = {a["name"] for a in artifacts if not a["expired"] and a["size_in_bytes"] > 0}
        required = {f"target-validation-{triplet}-{sha}" for triplet in ("x64-linux", "x64-windows", "x64-osx")}
        jobs = api(f"actions/runs/{run['id']}/jobs?per_page=100")["jobs"]
        if names >= required and any(j["name"] == "replay" and j["conclusion"] == "success" for j in jobs):
            print(f"Verified backend evidence: {run['html_url']}")
            return
    raise SystemExit("Run Validate shader backends on this main revision before release")


def plan(tree, event, skip_macos, tag, marketplace):
    revision = None
    if tag or marketplace:
        if event != "workflow_dispatch" or os.environ["GITHUB_REF"] != "refs/heads/main" or not tag:
            raise SystemExit("Releases require a tag and a manual dispatch from main")
        revision = require_main()
        check_version(tag)
        require_backends(revision)
    waived = event == "pull_request" and skip_macos
    reuse = event in ("pull_request", "merge_group")
    source = None
    if tag:
        source = find_build(tree, main_only=True, revision=revision)
    elif reuse:
        source = find_build(tree)
    missing = []
    if not source:
        if tag:
            raise SystemExit("No validated main artifact. Run Verify changes on main first.")
        source = find_build(tree, partial=True) if reuse else None
        if source:
            if not waived:
                missing = ["macos-latest"]
        else:
            missing = systems[:2] if waived else systems
    return {
        "tree": tree,
        "systems": json.dumps(missing, separators=(",", ":")),
        "run": source["run"] if source else "",
        "artifact": source["artifact"] if source else "",
        "waived": str(waived).lower(),
    }


if __name__ == "__main__":
    env = os.environ
    values = plan(output("git", "rev-parse", "HEAD^{tree}"), env["GITHUB_EVENT_NAME"],
                  env.get("SKIP_MACOS") == "true", env.get("RELEASE_TAG", ""), env.get("MARKETPLACE") == "true")
    with Path(env["GITHUB_OUTPUT"]).open("a") as out:
        for key, value in values.items():
            print(f"{key}={value}", file=out)
