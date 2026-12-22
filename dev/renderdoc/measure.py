"""Linux playground reference measurements. Run with python3 dev/renderdoc/measure.py."""

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from time import perf_counter_ns


def worker(work):
    import resource
    import tracemalloc
    sys.path.insert(0, str(work))
    from rd_replay import capture_file, replay
    from analysis import extract

    frame = Path(os.environ["PLAYGROUND_RDC"])
    samples = []
    for _ in range(21):
        begin = perf_counter_ns()
        with capture_file(frame) as handle:
            opened = perf_counter_ns()
            with replay(handle) as controller:
                ready = perf_counter_ns()
                modules = [r for r in controller.GetResources() if r.type.name == "Shader"]
                shaders = perf_counter_ns()
                inventory = controller.GetTextures() + controller.GetBuffers()
                end = perf_counter_ns()
                assert modules and inventory
                samples.append([opened - begin, ready - begin, shaders - ready, end - shaders])
    with capture_file(frame) as handle, replay(handle) as controller:
        tracemalloc.start()
        result = extract(controller)
        current, peak = tracemalloc.get_traced_memory()
        allocations = len(tracemalloc.take_snapshot().traces)
        tracemalloc.stop()
        assert result["shaders"]
    stats = dict(samples=samples, liveBlocks=allocations, liveBytes=current, peakBytes=peak,
                 processPeakKiB=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss)
    (work / "stats.json").write_text(json.dumps(stats))


if "PLAYGROUND_MEASURE" in os.environ:
    worker(Path(os.environ["PLAYGROUND_MEASURE"]))
    raise SystemExit

root = Path(__file__).resolve().parents[2]
with tempfile.TemporaryDirectory() as directory:
    work = Path(directory)
    helpers = root / "src/main/resources/renderdoc"
    for filename in ("analysis.py", "transfers.py", "rd_replay.py", "bindings.py", "detail.py", "dxil.py"):
        shutil.copyfile(helpers / filename, work / filename)
    (work / "qrenderdoc").mkdir()
    shutil.copyfile(helpers / "UI.config", work / "qrenderdoc/UI.config")
    env = dict(os.environ, XDG_DATA_HOME=directory, QT_QPA_PLATFORM="offscreen", PLAYGROUND_MEASURE=directory,
               PLAYGROUND_RDC=str(root / "build/renderdoc/frame.rdc"))
    subprocess.run(["qrenderdoc", "--python", Path(__file__).resolve()], env=env, cwd=work, timeout=90, check=True)
    stats = json.loads((work / "stats.json").read_text())
    for label, times in zip(("container", "controller", "module IDs", "inventory"), zip(*stats.pop("samples"))):
        values = sorted(times)
        print(f"{label} median={values[10]} p95={values[19]} p99={values[20]} ns")
    print(stats)
