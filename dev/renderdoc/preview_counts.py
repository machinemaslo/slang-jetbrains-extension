"""Audit native calls for the viewport recorded by the opt-in GraphProfile test (Linux)."""

from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import traceback


def audit(work):
    import resource
    sys.path.insert(0, str(work))
    import previews
    import rd_replay

    calls = dict(opens=0, seeks=[], readback=0, fullMip=0, pixels=0)

    class Output:
        def __init__(self, output):
            self.output = output

        def __getattr__(self, key):
            return getattr(self.output, key)

        def DrawThumbnail(self, width, height, *args):
            payload = self.output.DrawThumbnail(width, height, *args)
            calls["readback"] += len(payload)
            calls["pixels"] += width * height
            return payload

    class Controller:
        def __init__(self, controller):
            self.controller = controller

        def __getattr__(self, key):
            return getattr(self.controller, key)

        def SetFrameEvent(self, event, force):
            calls["seeks"].append(event)
            return self.controller.SetFrameEvent(event, force)

        def CreateOutput(self, *args):
            return Output(self.controller.CreateOutput(*args))

        def GetTextureData(self, *args):
            data = self.controller.GetTextureData(*args)
            calls["fullMip"] += len(data)
            return data

    @contextmanager
    def replay(handle):
        with rd_replay.replay(handle) as controller:
            calls["opens"] += 1
            yield Controller(controller)

    previews.replay = replay
    request = json.loads((work / "request.json").read_text())
    items = request["items"]
    result = previews.execute(request, work)
    assert result["statuses"] == ["ok"] * len(items), result
    sizes = [len((work / f"{i}.rgb").read_bytes()) for i in range(len(items))]
    assert calls["opens"] == 1 and calls["fullMip"] == 0
    assert calls["seeks"] == sorted(set(calls["seeks"]))
    assert len(calls["seeks"]) <= len({(i["event"], i["before"]) for i in items})
    assert sum(sizes) == 12 * len(items) + 3 * calls["pixels"]
    calls.update(images=len(items), returned=sum(sizes), peakKiB=resource.getrusage(resource.RUSAGE_SELF).ru_maxrss)
    (work / "counts.json").write_text(json.dumps(calls))


if "GRAPH_AUDIT_WORK" in os.environ:
    directory = Path(os.environ["GRAPH_AUDIT_WORK"])
    try:
        audit(directory)
    except Exception:
        (directory / "error").write_text(traceback.format_exc())
    raise SystemExit


root = Path(__file__).resolve().parents[2]
capture = root / "build/renderdoc/extended.rdc"
helpers = root / "src/main/resources/renderdoc"
log = Path(sys.argv[1]).read_text()
digest = re.search(r"GraphProfile sha256=(\w+)", log).group(1)
assert hashlib.sha256(capture.read_bytes()).hexdigest() == digest
requests = json.loads(re.search(r"GraphProfile requests=(\[.*\])", log).group(1))


def measure(items):
    with tempfile.TemporaryDirectory() as name:
        work = Path(name)
        for helper in ("previews.py", "rd_replay.py"):
            shutil.copyfile(helpers / helper, work / helper)
        (work / "qrenderdoc").mkdir()
        shutil.copyfile(helpers / "UI.config", work / "qrenderdoc/UI.config")
        (work / "request.json").write_text(json.dumps(dict(path=str(capture), images=1, items=items)))
        env = dict(os.environ, GRAPH_AUDIT_WORK=name, QT_QPA_PLATFORM="offscreen",
                   HOME=name, XDG_DATA_HOME=name, XDG_CONFIG_HOME=name, XDG_CACHE_HOME=name)
        subprocess.run(["qrenderdoc", "--python", Path(__file__).resolve()], env=env, cwd=work,
                       stdout=subprocess.DEVNULL, timeout=45, check=True)
        if (work / "error").exists():
            raise RuntimeError((work / "error").read_text())
        return json.loads((work / "counts.json").read_text())


print("batch", measure(requests))
for request in requests:
    print("single", measure([request]))
print("selected", measure([dict(requests[0], large=True)]))
