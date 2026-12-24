"""Container preflight and replay metadata. No editor or playground dependencies."""

import hashlib
from time import perf_counter_ns
import renderdoc as rd
from analysis import extract
from rd_replay import Failure, capture_file, replay


def probe(handle):
    version = rd.GetVersionString()
    required = ("OpenFile", "LocalReplaySupport", "OpenCapture", "DriverName", "RecordedMachineIdent")
    if not all(hasattr(handle, method) for method in required):
        raise Failure("BINDINGS", version)
    devices = handle.GetAvailableGPUs()
    apis = sorted({rd.GraphicsAPI(api).name for device in devices for api in device.apis})
    images = hasattr(rd, "CreateHeadlessWindowingData") and hasattr(rd.ReplayOutput, "DrawThumbnail")
    return {"version": version, "apis": apis, "gpus": [device.name for device in devices],
            "images": 1 if images else 0}


def recorded_vulkan(controller):
    # Resolve the selected physical device, not necessarily the first enumerated adapter.
    adapters = {}
    application = None
    for chunk in controller.GetStructuredFile().chunks[:128]:
        if chunk.name == "vkCreateInstance":
            params = chunk.FindChild("InitParams")
            name = params.FindChild("AppName") if params else None
            application = name.AsString()[:512] if name else None
        elif chunk.name == "vkEnumeratePhysicalDevices":
            device = chunk.FindChild("PhysicalDevice")
            props = chunk.FindChild("physProps")
            if device and props:
                name = props.FindChild("deviceName")
                version = props.FindChild("driverVersion")
                adapters[str(device.AsResourceId())] = {
                    "gpu": name.AsString()[:512] if name else None,
                    "driver": str(version.AsInt()) if version else None,
                }
        elif chunk.name == "vkCreateDevice":
            device = chunk.FindChild("physicalDevice")
            if device:
                return {"application": application, **adapters.get(str(device.AsResourceId()), {})}
            break
    return {"application": application}


def summarize(controller):
    props = controller.GetAPIProperties()
    frame = controller.GetFrameInfo()
    analysis = extract(controller)
    modules = analysis["shaders"].values()
    recorded = recorded_vulkan(controller) if props.pipelineType == rd.GraphicsAPI.Vulkan else {}
    return {
        **recorded,
        "replayDriver": rd.GetDriverInformation(props.localRenderer).version,
        "degraded": props.degraded,
        "frame": frame.frameNumber,
        "time": frame.captureTime,
        "draws": sum(bool({"Drawcall", "MeshDispatch"}.intersection(e["flags"])) for e in analysis["events"]),
        "dispatches": sum(bool({"Dispatch", "DispatchRay"}.intersection(e["flags"])) for e in analysis["events"]),
        "stages": sorted({m["stage"] for m in modules}),
        "debug": any(m["sources"] for m in modules),
        "analysis": analysis,
    }


def execute(request):
    path = request["path"]
    start = perf_counter_ns()
    with capture_file(path) as handle:
        if request["operation"] == "probe":
            return probe(handle)
        support = handle.LocalReplaySupport()
        result = {
            "api": handle.DriverName(),
            "machine": handle.RecordedMachineIdent().strip(),
            "support": support.name,
        }
        if request["operation"] == "header":
            return result
        with replay(handle, support) as controller:
            opened = perf_counter_ns() - start
            result.update(summarize(controller))
            result["analysis"]["timings"]["open"] = opened

    # Only full inspection pays for a content identity. Stream even multi-GB captures.
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    result["sha256"] = digest.hexdigest()
    return result
