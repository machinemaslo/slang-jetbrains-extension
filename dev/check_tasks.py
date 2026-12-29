"""Verify Gradle's task selection independently for every public entry point."""

import re
import subprocess

from gpu_validation import SUITES


validation = {":" + name for name in SUITES}
for task in ("fastCheck", "gpuTest", "check", "build", "renderDocTest", "releaseCheck", *SUITES):
    output = subprocess.check_output(["./gradlew", "--console=plain", "--dry-run", task], text=True)
    tasks = set(re.findall(r"^(:\S+) SKIPPED$", output, re.MULTILINE))
    assert ":" + task in tasks, tasks
    assert tasks & validation == ({":" + task} if task in SUITES else set()), tasks
    assert (":verifyPlugin" in tasks) == (task == "releaseCheck"), tasks
    assert (":installTestDependencies" in tasks) == (task in {"check", "build", "releaseCheck"}), tasks
    if task == "fastCheck":
        assert ":fastTest" in tasks and ":buildPlugin" not in tasks, tasks
        assert not any("sandbox" in name.lower() or "searchableoptions" in name.lower() for name in tasks), tasks
    elif task in {"gpuTest", "renderDocTest", *SUITES}:
        assert ":prepareSandbox_" + task in tasks and ":prepareTestSandbox" not in tasks, tasks
    else:
        assert {":test", ":verifyPluginProjectConfiguration", ":verifyPluginStructure"} <= tasks, tasks
        assert not tasks.intersection({":gpuTest", ":fastTest", ":benchmarkGpu", ":renderDocTest"}), tasks
    print(task, "OK")
