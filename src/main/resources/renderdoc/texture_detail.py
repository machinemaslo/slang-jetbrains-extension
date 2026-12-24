"""Texture readback, pixel history and comparison with the previous event."""

import hashlib

import renderdoc as rd
from rd_replay import measured, require, row


def values(pixel, component):
    if component == "UInt":
        return tuple(pixel.uintValue)
    if component == "SInt":
        return tuple(pixel.intValue)
    return tuple(pixel.floatValue)


def history(c, texture, x, y, sub, cast, component):
    require(getattr(c.GetAPIProperties(), "pixelHistory", False) and hasattr(c, "PixelHistory"))
    failures = ("backfaceCulled", "depthBoundsFailed", "depthClipped", "depthTestFailed", "predicationSkipped",
                "sampleMasked", "scissorClipped", "shaderDiscarded", "stencilTestFailed", "unboundPS", "viewClipped")

    def describe(mod):
        if not mod.IsValid():
            return "—"
        if component == "Depth":
            return f"{mod.depth} / {mod.stencil}"
        return values(mod.col, component)

    rows = []
    for change in measured("readback", c.PixelHistory, texture.resourceId, x, y, sub, cast):
        state = "Passed" if change.Passed() else ", ".join(k for k in failures if getattr(change, k, False))
        rows.append(row(change.eventId, state or "—", describe(change.preMod), describe(change.postMod)))
        require(len(rows) <= 8192)
    return rows


def defined_load(c, timeline, event, resource):
    """Do not compare a discarded Vulkan attachment with the draw result."""
    pipe = c.GetPipelineState()
    targets = list(pipe.GetOutputTargets())
    slots = [i for i, t in enumerate(targets) if t.resource == resource]
    depth = pipe.GetDepthTarget().resource == resource
    if not pipe.IsCaptureVK() or not (slots or depth):
        return True
    for a in reversed(timeline):
        if a.eventId >= event:
            continue
        if resource in a.outputs or resource == a.depthOut:
            if a.flags & rd.ActionFlags.Drawcall:
                return True
        if a.flags & rd.ActionFlags.BeginPass:
            chunk = c.GetStructuredFile().chunks[a.events[-1].chunkIndex]
            info = chunk.FindChild("pRenderingInfo")
            if not info:
                return False
            array = info.FindChild("pColorAttachments")
            target = info.FindChild("pDepthAttachment") if depth else (
                array.GetChild(slots[0]) if array and slots[0] < array.NumChildren() else None)
            load = target.FindChild("loadOp") if target else None
            return bool(load and load.AsInt() in (0, 1))
    return False


def texture_detail(c, timeline, previous, q, work, result):
    item = q["image"]
    t = next((t for t in c.GetTextures() if str(t.resourceId) == item["resource"]), None)
    mip, layer, sample = item["mip"], item["layer"], item["sample"]
    event = item["event"]
    require(t and event in previous and 0 <= mip < t.mips and 0 <= sample < max(1, t.msSamp))
    w, h, depth = [max(1, n >> mip) for n in (t.width, t.height, t.depth)]
    x, y = q["x"], q["y"]
    require(0 <= layer < max(t.arraysize, depth) and 0 <= x < w and 0 <= y < h)
    sub = rd.Subresource(mip, layer, sample)
    fmt = t.format
    cast = getattr(rd.CompType, item["component"] or "Typeless", None)
    require(cast is not None)
    component = fmt.compType.name if cast == rd.CompType.Typeless else cast.name
    measured("seek", c.SetFrameEvent, previous[event] if item["before"] else event, True)
    if q["kind"] == "HISTORY":
        result["rows"] = history(c, t, x, y, sub, cast, component)
        return
    if q["kind"] == "PICK":
        pixel = measured("readback", c.PickPixel, t.resourceId, x, y, sub, cast)
        if item["stencil"]:
            require(fmt.type.name in ("D16S8", "D24S8", "D32S8"))
            result["rows"] = [row(event, "Stencil", round(pixel.floatValue[1] * 255))]
        else:
            result["rows"] = [row(event, component, *values(pixel, component))]
        return
    require(fmt.type.name == "Regular" and 1 <= fmt.compCount <= 4 and fmt.compByteWidth in (1, 2, 4)
            and not item["stencil"] and component in ("Float", "SInt", "UInt", "UNorm", "SNorm", "UNormSRGB", "Depth"))
    step = q["step"]
    require(1 <= step <= 65536)
    width, height = min(1024, (w-x+step-1)//step), min(1024, (h-y+step-1)//step)
    pixel = fmt.compCount * fmt.compByteWidth
    size = w * h * pixel
    # RenderDoc only provides entire-mip readback. Cap it before making the native call.
    require(size * depth <= 256 * 1024 * 1024)

    def save(name):
        subresource = rd.Subresource(mip, 0 if depth > 1 else layer, sample)
        raw = memoryview(measured("readback", c.GetTextureData, t.resourceId, subresource))
        require(len(raw) == size * depth)
        start = layer * size if depth > 1 else 0
        if q.get("fingerprint") and name == "tile.bin":
            # Hash the complete selected slice before subsampling the statistics tile.
            result["sliceDigest"] = hashlib.sha256(raw[start:start + size]).hexdigest()
        with (work / name).open("wb") as stream:
            for i in range(height):
                offset = start + ((y + i * step) * w + x) * pixel
                if step == 1:
                    stream.write(raw[offset:offset + width * pixel])
                else:
                    line = bytearray(width * pixel)
                    for channel in range(pixel):
                        pos = offset + channel
                        line[channel::pixel] = raw[pos:pos + width * step * pixel:step * pixel]
                    stream.write(line)

    save("tile.bin")
    paired = q["compare"] and not item["before"] and defined_load(c, timeline, event, t.resourceId)
    if paired:
        measured("seek", c.SetFrameEvent, previous[event], True)
        save("prior.bin")
    result.update(width=width, height=height, channels=fmt.compCount, bytes=fmt.compByteWidth,
                  component=component, bgra=fmt.BGRAOrder(), paired=paired)
