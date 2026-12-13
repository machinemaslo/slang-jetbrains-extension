"""One versioned request per process. No native bindings are loaded into the IDE."""

import json
import os
from pathlib import Path
import sys


WORK = Path(os.environ["SLANG_RENDERDOC_WORK"])
VERSION = 1


def main(request):
    if request["protocol"] != VERSION or request["operation"] not in ("probe", "header", "inspect", "control"):
        return {"error": "PROTOCOL", "detail": "request"}
    standalone = request["standalone"]
    if standalone and request.get("modules"):
        sys.path.insert(0, request["modules"])
    # -I excludes the script directory; only add our private extracted package.
    sys.path.insert(0, str(WORK))
    try:
        import renderdoc as rd
        import metadata
        if standalone:
            rd.InitialiseReplay(rd.GlobalEnvironment(), [])
    except (ImportError, AttributeError, OSError) as exc:
        return {"error": "BINDINGS", "detail": str(exc)[:2048]}
    try:
        if request["operation"] == "control":
            target = rd.CreateTargetControl("", request["ident"], "Slang IDE", False)
            if not target:
                return {"error": "START"}
            try:
                pid = target.GetPID()
                if not target.Connected() or not pid or request["pid"] not in (0, pid):
                    return {"error": "START"}
                if request["pid"]:
                    target.TriggerCapture(1)
                    target.ReceiveMessage(None)
                return {"data": {"pid": pid}}
            finally:
                target.Shutdown()
        return {"data": metadata.execute(request)}
    finally:
        if standalone:
            rd.ShutdownReplay()


try:
    reply = main(json.loads((WORK / "request.json").read_text(encoding="utf-8")))
except Exception as error:
    reply = {"error": getattr(error, "code", "HELPER"), "detail": str(error)[:2048]}
reply["protocol"] = VERSION
payload = json.dumps(reply, separators=(",", ":"))
if len(payload) > 8 * 1024 * 1024:
    payload = json.dumps(dict(protocol=VERSION, error="HELPER", detail="analysis size limit"))
(WORK / "reply.json").write_text(payload, encoding="utf-8")
# SystemExit tells qrenderdoc --python not to enter its interactive event loop.
raise SystemExit
