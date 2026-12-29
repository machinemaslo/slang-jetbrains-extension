"""Serialized replay on the host's script thread. Only the capture and controller outlive a job."""

import time

entered = time.time_ns()

from contextlib import ExitStack
import hashlib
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


class AnalysisPages:
    """Write each event as the controller advances. Keep at most one unfinished page."""
    def __init__(self, directory):
        self.directory = directory
        self.pages = []
        self.page = bytearray()
        self.total = 0
        self.section = "events"
        self.layouts = {}
        self.layout_bytes = 0
        self.events = 0
        self.accesses = 0

    def flush(self):
        if not self.page:
            return
        self.page[-1] = ord("}" if self.section == "shaders" else "]")
        (self.directory / f"analysis-{len(self.pages)}.json").write_bytes(self.page)
        self.pages.append(dict(section=self.section, size=len(self.page), digest=hashlib.sha256(self.page).hexdigest()))
        self.page.clear()

    def append(self, row):
        if self.section == "events":
            self.accesses += len(row["accesses"])
            if self.accesses > 8_000_000:
                raise ValueError("access limit")
            if row.get("descriptors"):
                layout = json.dumps(row["descriptors"], separators=(",", ":")).encode()
                source = self.layouts.get(layout)
                if source is not None:
                    row = dict(row, descriptorRef=source)
                    del row["descriptors"]
                elif self.layout_bytes + len(layout) <= 8 * 1024 * 1024:
                    self.layouts[layout] = self.events
                    self.layout_bytes += len(layout)
            self.events += 1
        if self.section == "shaders":
            encoded = json.dumps({row[0]: row[1]}, separators=(",", ":"))[1:-1].encode()
        else:
            encoded = json.dumps(row, separators=(",", ":")).encode()
        self.total += len(encoded) + 2
        if self.total > 512 * 1024 * 1024:
            raise ValueError(f"analysis size limit in {self.section}")
        if len(encoded) + 2 > LIMIT:
            raise ValueError(f"{self.section} row size limit")
        if len(self.page) + len(encoded) + 1 > 1024 * 1024:
            self.flush()
        if not self.page:
            self.page.extend(b"{" if self.section == "shaders" else b"[")
        self.page.extend(encoded)
        self.page.append(44)

    def finish(self, analysis):
        self.flush()
        del analysis["events"]
        for section in ("shaders", "resources"):
            self.section = section
            rows = analysis.pop(section)
            for row in rows.items() if section == "shaders" else rows:
                self.append(row)
            self.flush()
        analysis["pages"] = self.pages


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
        if request.get("frame", 0) > 0:
            target.QueueCapture(request["frame"], 1)
            target.ReceiveMessage(None)
        elif request["pid"] or request.get("frame") == -1:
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
        self.previous = None

    def close(self):
        self.key = self.controller = self.previous = None
        self.stack.close()

    def execute(self, rd, request, directory):
        import metadata
        from rd_replay import Failure, capture_file, replay
        operation = request["operation"]
        if operation == "inspect":
            # Reuse the interpreter, never a controller from another revision.
            self.close()
            pages = AnalysisPages(directory) if request.get("pages") else None
            data = metadata.execute(request, pages)
            if pages is not None:
                pages.finish(data["analysis"])
            return data
        if directory == WORK:
            if operation == "control":
                return control(rd, request)
            if operation in ("probe", "header"):
                return metadata.execute(request)
        if operation not in ("images", "detail", "bindings"):
            raise Failure("PROTOCOL", "operation")

        key = request["path"], request.get("revision")
        if key != self.key:
            self.close()
            handle = self.stack.enter_context(capture_file(request["path"]))
            self.controller = self.stack.enter_context(replay(handle))
            self.key = key
        if operation == "bindings":
            from graph_inputs import expanded_bindings
            return expanded_bindings(self.controller, request)
        if self.previous is None:
            from rd_replay import predecessors
            self.previous = predecessors(self.controller)
        from replacement import temporary_shader
        with ExitStack() as replacements:
            for index, change in enumerate(request.get("replacements", [])):
                if "payload" in change:
                    size = change["payload"]
                    if not 20 <= size <= 4194304:
                        raise Failure("PROTOCOL", "replacement length")
                    with (directory / f"shader-{index}.spv").open("rb") as stream:
                        code = stream.read(size + 1)
                    if len(code) != size or hashlib.sha256(code).hexdigest() != change["digest"]:
                        raise Failure("PROTOCOL", "replacement digest")
                    change["code"] = code
                replacements.enter_context(temporary_shader(self.controller, change))
            if operation == "images":
                import previews
                return previews.execute(request, directory, self.controller, self.previous)
            import detail
            return detail.execute(request, directory, self.controller, self.previous)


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
