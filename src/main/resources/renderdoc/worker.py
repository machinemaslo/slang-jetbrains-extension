"""Serialized replay on the host's script thread. Only the capture and controller outlive a job."""

import time

entered = time.time_ns()

from contextlib import ExitStack
import json
import os
from pathlib import Path
import sys


WORK = Path(os.environ["SLANG_RENDERDOC_WORK"])
VERSION = 1
LIMIT = 8 * 1024 * 1024


def read_request(directory):
    with (directory / "request.json").open("rb") as stream:
        raw = stream.read(LIMIT + 1)
    if len(raw) > LIMIT:
        raise ValueError("request size limit")
    request = json.loads(raw)
    if request["protocol"] != VERSION:
        raise ValueError("protocol")
    return request


def publish(directory, reply):
    reply["protocol"] = VERSION
    payload = json.dumps(reply, separators=(",", ":"))
    if len(payload) > LIMIT:
        payload = json.dumps(dict(protocol=VERSION, error="HELPER", detail="analysis size limit"))
    pending = directory / "reply.tmp"
    pending.write_text(payload, encoding="utf-8")
    pending.replace(directory / "reply.json")


def control(rd, request):
    from rd_replay import Failure
    target = rd.CreateTargetControl("", request["ident"], "Slang IDE", False)
    if not target:
        raise Failure("START", "target control")
    try:
        pid = target.GetPID()
        if not target.Connected() or not pid or request["pid"] not in (0, pid):
            raise Failure("START", "target PID")
        if request["pid"]:
            target.TriggerCapture(1)
            target.ReceiveMessage(None)
        return {"pid": pid}
    finally:
        target.Shutdown()


class Session:
    def __init__(self):
        self.stack = ExitStack()
        self.key = None
        self.controller = None

    def close(self):
        self.key = self.controller = None
        self.stack.close()

    def execute(self, rd, request, directory):
        import metadata
        from rd_replay import Failure, capture_file, replay
        operation = request["operation"]
        if directory == WORK:
            if operation == "control":
                return control(rd, request)
            if operation in ("probe", "header", "inspect"):
                return metadata.execute(request)
        if operation not in ("images", "detail"):
            raise Failure("PROTOCOL", "operation")

        key = request["path"], request.get("revision")
        if key != self.key:
            self.close()
            handle = self.stack.enter_context(capture_file(request["path"]))
            self.controller = self.stack.enter_context(replay(handle))
            self.key = key
        if operation == "images":
            import previews
            return previews.execute(request, directory, self.controller)
        import detail
        return detail.execute(request, directory, self.controller)


def serve():
    persistent = os.environ.get("SLANG_RENDERDOC_SESSION") == "1"
    directory = WORK / "1" if persistent else WORK
    session = Session()
    standalone = False
    try:
        request = read_request(directory)
        if request["standalone"] and request.get("modules"):
            sys.path.insert(0, request["modules"])
        sys.path.insert(0, str(WORK))
        start = time.perf_counter_ns()
        try:
            import renderdoc as rd
            from rd_replay import timings
            if request["standalone"]:
                rd.InitialiseReplay(rd.GlobalEnvironment(), [])
                standalone = True
        except (ImportError, AttributeError, OSError) as exc:
            publish(directory, dict(error="BINDINGS", detail=str(exc)[:2048]))
            return
        timings.update(entry=entered, init=time.perf_counter_ns() - start)
        number = 1
        while True:
            try:
                data = session.execute(rd, request, directory)
                publish(directory, dict(data=data, timings=timings))
            except Exception as exc:
                publish(directory, dict(error=getattr(exc, "code", "HELPER"), detail=str(exc)[:2048]))
                return
            if not persistent:
                return
            del data
            timings.clear()
            number += 1
            directory = WORK / str(number)
            # qrenderdoc owns the host's standard streams. A private, numbered mailbox
            # keeps log output out of the protocol and bounds orphan lifetime after IDE exit.
            idle = time.monotonic()
            while not (directory / "request.json").exists():
                elapsed = time.monotonic() - idle
                if elapsed > 75 or (WORK / "stop").exists() or not WORK.exists():
                    return
                time.sleep(0.002 if elapsed < 0.25 else 0.025)
            request = read_request(directory)
    except Exception as exc:
        publish(directory, dict(error=getattr(exc, "code", "HELPER"), detail=str(exc)[:2048]))
    finally:
        try:
            session.close()
        finally:
            if standalone:
                rd.ShutdownReplay()


serve()
# SystemExit prevents qrenderdoc --python from entering its interactive event loop.
raise SystemExit
