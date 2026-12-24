"""Reuse successful Build and verify distributions for identical Git trees."""

import json
import os
from pathlib import Path

from release import api, check_version, output, require_main


systems = ["ubuntu-latest", "windows-latest", "macos-latest"]


def find_build(tree, *, main_only=False, partial=False):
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


def plan(tree, event, skip_macos, tag, marketplace):
    if tag or marketplace:
        if event != "workflow_dispatch" or os.environ["GITHUB_REF"] != "refs/heads/main" or not tag:
            raise SystemExit("Releases require a tag and a manual dispatch from main")
        require_main()
        check_version(tag)
    waived = event == "pull_request" and skip_macos
    source = find_build(tree, main_only=bool(tag))
    missing = []
    if not source:
        if tag:
            raise SystemExit("No validated main artifact. Run Build and verify with a blank tag first.")
        source = find_build(tree, partial=True)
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
                  env["SKIP_MACOS"] == "true", env["RELEASE_TAG"], env["MARKETPLACE"] == "true")
    with Path(env["GITHUB_OUTPUT"]).open("a") as out:
        for key, value in values.items():
            print(f"{key}={value}", file=out)
