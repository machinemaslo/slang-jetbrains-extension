"""GPU-scaled, event-local previews. Only bounded RGB pixels leave the replay process."""

import struct
from contextlib import ExitStack
import renderdoc as rd
from rd_replay import Failure, actions, capture_file, measured, replay


def stencil_view(controller, texture, sub, width, height):
    if texture.format.type.name not in ("D16S8", "D24S8", "D32S8"):
        return b""
    # RenderDoc exposes the stencil aspect of a packed depth target as green.
    output = controller.CreateOutput(rd.CreateHeadlessWindowingData(width, height), rd.ReplayOutputType.Texture)
    if not output:
        return b""
    try:
        display = rd.TextureDisplay()
        display.resourceId = texture.resourceId
        display.subresource = sub
        display.scale = 0.0
        display.red = display.blue = display.alpha = False
        display.green = True
        display.linearDisplayAsGamma = False
        output.SetTextureDisplay(display)
        output.Display()
        return measured("readback", output.ReadbackOutputTexture)
    finally:
        output.Shutdown()


def extract(controller, output, texture, item, target):
    mip, layer, sample = item["mip"], item["layer"], item["sample"]
    if not 0 <= mip < texture.mips or not 0 <= sample < max(1, texture.msSamp):
        return "range"
    if not 0 <= layer < max(texture.arraysize, texture.depth >> mip):
        return "range"
    width, height = max(1, texture.width >> mip), max(1, texture.height >> mip)
    limit = (1280, 800) if item["large"] else (380, 212)
    scale = min(1.0, limit[0] / width, limit[1] / height)
    w, h = max(1, round(width * scale)), max(1, round(height * scale))
    cast = getattr(rd.CompType, item["component"] or "Typeless", None)
    if cast is None:
        return "unsupported"
    sub = rd.Subresource(mip, layer, sample)
    # RenderDoc's display transform handles depth, integer and floating point
    # formats. This is a visualization, never the source of numeric pixel data.
    if item["stencil"]:
        rgb = stencil_view(controller, texture, sub, w, h)
    else:
        rgb = measured("readback", output.DrawThumbnail, w, h, texture.resourceId, sub, cast)
    if len(rgb) == w * h * 4:
        # Some bindings document RGBA, others return tightly packed RGB.
        packed = bytearray(w * h * 3)
        for channel in range(3):
            packed[channel::3] = rgb[channel::4]
        rgb = packed
    if len(rgb) != w * h * 3:
        return "unsupported"
    target.write_bytes(struct.pack(">III", w, h, max(1, texture.msSamp)) + rgb)
    return "ok"


def execute(request, work, controller=None):
    items = request["items"]
    if request["images"] != 1 or not 1 <= len(items) <= 12 or sum(i["large"] for i in items) > 1:
        raise Failure("PROTOCOL", "image batch")
    statuses = ["unavailable"] * len(items)
    with ExitStack() as stack:
        if controller is None:
            handle = stack.enter_context(capture_file(request["path"]))
            controller = stack.enter_context(replay(handle))
        textures = {str(t.resourceId): t for t in controller.GetTextures()}
        events = set()
        for action in actions(controller):
            events.add(action.eventId)
            events.update(event.eventId for event in action.events)
        # API events include transitions and load operations between draws.
        ordered = sorted(events)
        previous = dict(zip(ordered, [0] + ordered))
        groups = {}
        for index, item in enumerate(items):
            event = item["event"]
            if event not in events or item["resource"] not in textures:
                continue
            position = previous[event] if item["before"] else event
            groups.setdefault(position, []).append(index)
        output = controller.CreateOutput(rd.CreateHeadlessWindowingData(1, 1), rd.ReplayOutputType.Texture)
        if not output:
            raise Failure("UNSUPPORTED", "headless output")
        try:
            for position in sorted(groups):
                measured("seek", controller.SetFrameEvent, position, True)
                for index in groups[position]:
                    item = items[index]
                    try:
                        statuses[index] = extract(controller, output, textures[item["resource"]], item,
                                                  work / f"{index}.rgb")
                    except (AttributeError, RuntimeError, ValueError, TypeError, OverflowError, OSError):
                        statuses[index] = "unsupported"
        finally:
            output.Shutdown()
    return {"images": 1, "statuses": statuses}
