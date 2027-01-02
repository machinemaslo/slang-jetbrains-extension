"""Verify Gradle's task selection independently for every public entry point."""

import re
import subprocess

from gpu_validation import SUITES


validation = {":" + name for name in SUITES}
for task in ("fastCheck", "gpuTest", "check", "build", "renderDocTest", "validationBenchmark", "releaseCheck", *SUITES):
    output = subprocess.check_output(["./gradlew", "--console=plain", "--dry-run", task], text=True)
    tasks = set(re.findall(r"^(:\S+) SKIPPED$", output, re.MULTILINE))
    assert ":" + task in tasks, tasks
    assert tasks & validation == ({":" + task} if task in SUITES else set()), tasks
    assert (":verifyPlugin" in tasks) == (task == "releaseCheck"), tasks
    worker = task in {"check", "build", "releaseCheck", "validationBenchmark", "renderDocTest",
                      "gpuIdePerformanceTest", "gpuSoakTest"}
    assert (":installTestDependencies" in tasks) == worker, tasks
    assert (":compileWorker" in tasks) == worker, tasks
    if task == "fastCheck":
        assert ":fastTest" in tasks and ":buildPlugin" not in tasks, tasks
        assert not any("sandbox" in name.lower() or "searchableoptions" in name.lower() for name in tasks), tasks
    elif task in {"gpuTest", "renderDocTest", "validationBenchmark", *SUITES}:
        assert ":prepareSandbox_" + task in tasks and ":prepareTestSandbox" not in tasks, tasks
    else:
        assert {":test", ":verifyPluginProjectConfiguration", ":verifyPluginStructure"} <= tasks, tasks
        assert not tasks.intersection({":gpuTest", ":fastTest", ":benchmarkGpu", ":renderDocTest", ":validationBenchmark"}), tasks
    print(task, "OK")
