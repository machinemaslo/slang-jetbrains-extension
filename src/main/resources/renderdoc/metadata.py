"""Container preflight and replay metadata. No editor or playground dependencies."""

import hashlib
import renderdoc as rd
from rd_replay import Failure, actions, capture_file, replay


def probe(handle):
    version = rd.GetVersionString()
    required = ("OpenFile", "LocalReplaySupport", "OpenCapture", "DriverName", "RecordedMachineIdent")
    if not all(hasattr(handle, method) for method in required):
        raise Failure("BINDINGS", version)
    devices = handle.GetAvailableGPUs()
    apis = sorted({rd.GraphicsAPI(api).name for device in devices for api in device.apis})
    return {"version": version, "apis": apis, "gpus": [device.name for device in devices]}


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


def counts(controller):
    draws = dispatches = 0
    flags = rd.ActionFlags
    draw = flags.Drawcall | getattr(flags, "MeshDispatch", 0)
    dispatch = flags.Dispatch | getattr(flags, "DispatchRay", 0)
    for action in actions(controller):
        if action.flags & draw:
            draws += 1
        if action.flags & dispatch:
            dispatches += 1
    return draws, dispatches


def shader_summary(controller):
    # Inventory modules once. Do not replay individual draws or read back texture/buffer data.
    stages = set()
    debug = False
    for resource in controller.GetResources():
        if resource.type != rd.ResourceType.Shader:
            continue
        for entry in controller.GetShaderEntryPoints(resource.resourceId):
            stages.add(entry.stage.name)
            if not debug:
                shader = controller.GetShader(rd.ResourceId.Null(), resource.resourceId, entry)
                debug = bool(shader and shader.debugInfo.files)
    return sorted(stages), debug


def summarize(controller):
    props = controller.GetAPIProperties()
    frame = controller.GetFrameInfo()
    draws, dispatches = counts(controller)
    stages, debug = shader_summary(controller)
    recorded = recorded_vulkan(controller) if props.pipelineType == rd.GraphicsAPI.Vulkan else {}
    return {
        **recorded,
        "replayDriver": rd.GetDriverInformation(props.localRenderer).version,
        "degraded": props.degraded,
        "frame": frame.frameNumber,
        "time": frame.captureTime,
        "draws": draws,
        "dispatches": dispatches,
        "stages": stages,
        "debug": debug,
    }


def execute(request):
    path = request["path"]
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
            result.update(summarize(controller))

    # Only full inspection pays for a content identity. Stream even multi-GB captures.
    digest = hashlib.sha256()
    with open(path, "rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    result["sha256"] = digest.hexdigest()
    return result
