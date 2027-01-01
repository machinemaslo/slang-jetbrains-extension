"""Executed by qrenderdoc --python. Only accepts the playground's two-draw fixture."""

import hashlib
import os
from pathlib import Path
import struct
import sys
import traceback

import renderdoc as rd


capture = Path(os.environ["PLAYGROUND_RDC"])
work = Path(os.environ.get("PLAYGROUND_WORK", capture.parent))
build = work.parent
root = Path(os.environ.get("PLAYGROUND_SOURCES", build.parents[1] / "dev/playground/renderdoc"))
stage = rd.ShaderStage.Pixel


def require(condition, message):
    if not condition:
        raise ValueError(message)


def interface(controller, event, shader):
    controller.SetFrameEvent(event, True)
    state = controller.GetPipelineState()
    reflection = state.GetShaderReflection(stage)
    if "PLAYGROUND_WORK" not in os.environ:
        require(reflection.rawBytes == (build / f"{shader}.spv").read_bytes(), "SPIR-V mismatch")
    source = root / f"{shader}.slang"
    text = source.read_text(encoding="utf-8-sig")
    embedded = [file for file in reflection.debugInfo.files if Path(file.filename).name == source.name]
    require(len(embedded) == 1 and embedded[0].contents.replace("\r\n", "\n") == text, "Source mismatch")
    digest = hashlib.sha256(text.encode()).hexdigest()
    return state, reflection, [source.name, reflection.entryPoint, digest]


def image(descriptor):
    require(descriptor.resource != rd.ResourceId.Null(), "Missing image")
    require(descriptor.numSlices == 1 and descriptor.numMips == 1, "Expected single-layer, single-mip view")
    return descriptor.resource, descriptor.firstMip, descriptor.firstSlice


def pixel(controller, resource):
    return controller.PickPixel(resource, 128, 128, rd.Subresource(), rd.CompType.Typeless).floatValue[:3]


def trace(controller, actions):
    first, second = (a.eventId for a in actions if a.flags & rd.ActionFlags.Drawcall)
    state, _, producer = interface(controller, first, "resolve.frag")
    outputs = [image(output) for output in state.GetOutputTargets()]
    require(len(outputs) == 2 and len(set(outputs)) == 2, "Expected two distinct resolve outputs")
    colors = [pixel(controller, output[0]) for output in outputs]

    state, reflection, consumer = interface(controller, second, "tonemap.frag")
    used, = state.GetReadOnlyResources(stage, True)
    resource, mip, layer = image(used.descriptor)
    slot = outputs.index((resource, mip, layer))
    binding = reflection.readOnlyResources[used.access.index]
    destination = [binding.fixedBindSetOrSpace, binding.fixedBindNumber]
    require(slot == 1 and destination == [2, 1], "Unexpected playground binding")
    usage = [(u.eventId, u.usage) for u in controller.GetUsage(resource)
             if first <= u.eventId <= second and u.usage != rd.ResourceUsage.Barrier]
    require(usage == [(first, rd.ResourceUsage.ColorTarget), (second, rd.ResourceUsage.PS_Resource)],
            f"Unexpected image history: {usage}")

    # Confirm the fragment result, not just that a descriptor was bound.
    final, = state.GetOutputTargets()
    actual = pixel(controller, final.resource)
    expected = [channel ** 0.5 for channel in colors[slot]]
    require(all(abs(a - b) <= 1 / 255 for a, b in zip(actual, expected)), "Tonemap pixel mismatch")
    key = f"{resource}/mip{mip}/layer{layer}/events{first}-{second}"
    rows = [["store", key, *producer, -1, slot], ["sample", key, *consumer, *destination]]
    return "slang-gpu-v1\n" + "".join("\t".join(map(str, row)) + "\n" for row in rows)


try:
    sys.path.insert(0, str(work))
    from rd_replay import actions, capture_file, replay
    from check_bindings import check_color_locations, check_roots

    check_roots()

    with capture_file(capture) as handle, replay(handle) as controller:
        check_color_locations(controller, next(a for a in actions(controller) if a.flags & rd.ActionFlags.Drawcall))
        result = trace(controller, actions(controller))
    if "PLAYGROUND_EXTENDED" in os.environ:
        with capture_file(Path(os.environ["PLAYGROUND_EXTENDED"])) as handle, replay(handle) as controller:
            dispatch, = (a for a in actions(controller) if a.flags & rd.ActionFlags.Dispatch)
            controller.SetFrameEvent(dispatch.eventId, True)
            tiles, = (b for b in controller.GetBuffers() if b.length == 480)
            record = controller.GetBufferData(tiles.resourceId, 0, 36)
            require(struct.unpack("<f12x4ff", record) == (0.25, 1, 0, 0, 1, 0.5), "Compute tile mismatch")
    (work / "frame.slang-gpu.tsv").write_text(result)
except Exception:
    (work / "failure.txt").write_text(traceback.format_exc())
raise SystemExit
