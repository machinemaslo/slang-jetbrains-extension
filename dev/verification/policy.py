"""Required coverage. Each key identifies one hosted check and its local reproduction."""

import sys

from .catalog import HARNESS, plan
from .model import Check, TRIPLETS


BUILD = {
    "plan": Check("plan", "linux", (), ()),
    "quality": Check("quality", "linux", (), ("qodana",)),
    "fast": Check("fast", "linux", ("fast", "tasks", "workflow"), ("fast",)),
    "verify": Check("verify", "linux", ("compatibility",), ("plugin-verifier-IDEA", "verified-plugin")),
}
for platform, runner, integration in (
    ("linux", "ubuntu-latest", ("mcp",)),
    ("win32", "windows-latest", ("msbuild",)),
    ("darwin", "macos-latest", ()),
):
    packages = (f"tests-{runner}", f"plugin-distribution-{runner}")
    if integration:
        packages += (f"integration-tests-{runner}",)
    BUILD[f"plugin-{runner}"] = Check("test", platform, ("plugin", *integration), packages)

PRE_MERGE = {
    **BUILD,
    "replay": Check("backends", "linux", ("backend.replay",), ("backend-replay",)),
    "software": Check("performance", "linux", ("software-ide", "benchmark", "stability"), ("software-replay", "benchmarks")),
}
for platform, triplet in TRIPLETS.items():
    suites = ("native",)
    if platform == "linux":
        suites = (*HARNESS, "frontend", "safety", "sdk", "specialized", "extended", "reflection", "output-tools",
                  "validation-benchmark")
    artifacts = (f"target-validation-{triplet}",)
    if platform == "linux":
        artifacts += ("verification-harness", "specialized-targets")
    PRE_MERGE[f"fixtures-{triplet}"] = Check("backends", platform, suites, artifacts)


def local_suites(platform=sys.platform):
    """Run all native legs for this OS; cross-platform replay needs the other runners' bundles."""
    return plan(suite for key, check in PRE_MERGE.items() if check.platform == platform and key != "replay"
                for suite in check.suites)


def required(event):
    if event in ("pull_request", "merge_group"):
        return PRE_MERGE
    if event in ("push", "workflow_dispatch", "schedule"):
        return BUILD
    raise ValueError(f"unsupported candidate event: {event}")
