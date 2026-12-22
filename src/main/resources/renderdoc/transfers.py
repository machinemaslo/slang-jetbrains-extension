"""Read transfer arguments from structured capture data, without additional event seeks."""


def _rect(item):
    offset = item.FindChild("offset")
    extent = item.FindChild("extent")
    return dict(x=offset.FindChild("x").AsInt(), y=offset.FindChild("y").AsInt(),
                width=extent.FindChild("width").AsInt(), height=extent.FindChild("height").AsInt())


def _area(resource, mip, rect):
    width = max(1, resource["width"] >> mip)
    height = max(1, resource["height"] >> mip)
    if not (0 <= rect["x"] <= width - rect["width"] and 0 <= rect["y"] <= height - rect["height"]
            and rect["width"] > 0 and rect["height"] > 0):
        raise ValueError()
    return dict(area=rect, partial=rect["width"] != width or rect["height"] != height)


def _number(value):
    return format(value, ".9g").replace("nan", "NaN").replace("inf", "Inf")


def _color(value, resource):
    fmt = resource["format"]
    field = "uint32" if fmt.endswith("_UINT") else "int32" if fmt.endswith("_SINT") else "float32"
    array = value.FindChild(field)
    if not array or array.NumChildren() != 4:
        raise ValueError()
    return "(" + ", ".join(_number(array.GetChild(i).AsFloat()) if field == "float32"
                           else str(array.GetChild(i).AsInt()) for i in range(4)) + ")"


def _image_clear(chunk, targets, inventory):
    key = str(chunk.FindChild("image").AsResourceId())
    ranges = chunk.FindChild("pRanges")
    if key not in targets or ranges.NumChildren() != 1:
        return
    resource = inventory[key]
    sub = ranges.GetChild(0)
    mip = sub.FindChild("baseMipLevel").AsInt()
    layer = sub.FindChild("baseArrayLayer").AsInt()
    count = sub.FindChild("layerCount").AsInt()
    if not (0 <= mip < min(32, resource["mips"]) and sub.FindChild("levelCount").AsInt() == 1
            and 0 <= layer and 0 < count <= resource["layers"] - layer and resource["depth"] == 1):
        return
    mask = sub.FindChild("aspectMask").AsInt()
    if mask == 1:
        value = _color(chunk.FindChild("pColor"), resource)
    elif mask == 2 and "S8" not in resource["format"]:
        value = _number(chunk.FindChild("pDepthStencil").FindChild("depth").AsFloat())
    else:
        return
    targets[key].update(region=dict(mip=mip, mips=1, layer=layer, layers=count),
                        area=dict(x=0, y=0, width=max(1, resource["width"] >> mip),
                                  height=max(1, resource["height"] >> mip)),
                        aspect="color" if mask == 1 else "depth", clearValue=value)


def _clear(action, chunk, targets, inventory):
    # Resolve attachment indices through the recorded action, never through resource iteration order.
    attachments = []
    if chunk.name in ("vkCmdClearColorImage", "vkCmdClearDepthStencilImage"):
        _image_clear(chunk, targets, inventory)
        return
    if chunk.name in ("vkCmdBeginRendering", "vkCmdBeginRenderingKHR"):
        info = chunk.FindChild("pRenderingInfo")
        rect = _rect(info.FindChild("renderArea"))
        colors = info.FindChild("pColorAttachments")
        for i in range(min(colors.NumChildren() if colors else 0, len(action.outputs))):
            attachments.append((i, colors.GetChild(i)))
        attachments.append((-1, info.FindChild("pDepthAttachment")))
        attachments = [(i, item) for i, item in attachments if item and item.FindChild("loadOp")
                       and item.FindChild("loadOp").AsInt() == 1]
    elif chunk.name == "vkCmdClearAttachments":
        rects = chunk.FindChild("pRects")
        items = chunk.FindChild("pAttachments")
        if rects.NumChildren() != 1 or items.NumChildren() > 16:
            return
        rect = _rect(rects.GetChild(0).FindChild("rect"))
        for i in range(items.NumChildren()):
            item = items.GetChild(i)
            mask = item.FindChild("aspectMask").AsInt()
            if mask == 1:
                slot = item.FindChild("colorAttachment").AsInt()
                if 0 <= slot < len(action.outputs):
                    attachments.append((slot, item))
            elif mask == 2:
                attachments.append((-1, item))
    else:
        return

    assigned = {}
    for slot, item in attachments:
        key = str(action.depthOut if slot == -1 else action.outputs[slot])
        if key not in targets:
            continue
        if key in assigned:
            return
        resource = inventory[key]
        # A multi-slice attachment needs its image-view range before we can place the rectangle.
        if max(resource["mips"], resource["layers"], resource["depth"]) != 1:
            continue
        if slot == -1 and "S8" in resource["format"]:
            continue
        detail = _area(resource, 0, rect)
        value = item.FindChild("clearValue")
        clear = (_number(value.FindChild("depthStencil").FindChild("depth").AsFloat()) if slot == -1
                 else _color(value.FindChild("color"), resource))
        detail.update(region=dict(mip=0, mips=1, layer=0, layers=1),
                      aspect="depth" if slot == -1 else "color", slot=slot,
                      clearValue=clear)
        assigned[key] = detail
    for key, detail in assigned.items():
        targets[key].update(detail)


def _copy(chunk, accesses, inventory):
    regions = chunk.FindChildRecursively("pRegions")
    if not regions or regions.NumChildren() != 1:
        return
    item = regions.GetChild(0)
    updates = []
    for access in accesses:
        prefix = "src" if access["mode"] == "SOURCE" else "dst"
        resource = inventory[access["resource"]]
        offset = item.FindChild(prefix + "Offset")
        if resource["kind"] == "Buffer":
            start = offset.AsInt()
            size = item.FindChild("size").AsInt()
            if start < 0 or size <= 0 or start + size > resource["size"]:
                return
            updates.append(dict(region=dict(offset=start, size=size), partial=size != resource["size"]))
            continue
        sub = item.FindChild(prefix + "Subresource")
        mip = sub.FindChild("mipLevel").AsInt()
        layer = sub.FindChild("baseArrayLayer").AsInt()
        count = sub.FindChild("layerCount").AsInt()
        if not (0 <= mip < min(32, resource["mips"]) and 0 <= layer and 0 < count <= resource["layers"] - layer):
            return
        if resource["depth"] > 1:
            return
        if offset:
            extent = item.FindChild("extent")
            rect = dict(x=offset.FindChild("x").AsInt(), y=offset.FindChild("y").AsInt(),
                        width=extent.FindChild("width").AsInt(), height=extent.FindChild("height").AsInt())
        else:
            # Blits may reverse either axis, and their source and destination sizes may differ.
            corners = item.FindChild(prefix + "Offsets")
            x, right = sorted(corners.GetChild(i).FindChild("x").AsInt() for i in range(2))
            y, bottom = sorted(corners.GetChild(i).FindChild("y").AsInt() for i in range(2))
            rect = dict(x=x, y=y, width=right - x, height=bottom - y)
        detail = _area(resource, mip, rect)
        detail["region"] = dict(mip=mip, mips=1, layer=layer, layers=count)
        updates.append(detail)
    for access, detail in zip(accesses, updates):
        access.update(detail)


def describe_transfer(data, action, event, inventory):
    if not action or not action.events:
        return
    clears = {a["resource"]: a for a in event["accesses"] if a["evidence"] == "Clear"}
    copies = [a for a in event["accesses"] if a["mode"] in ("SOURCE", "DESTINATION")]
    if not clears and not copies:
        return
    try:
        index = action.events[-1].chunkIndex
        if not 0 <= index < len(data.chunks):
            return
        chunk = data.chunks[index]
        event["command"] = chunk.name[:128]
        if clears:
            _clear(action, chunk, clears, inventory)
        elif len(copies) == 2 and copies[0]["mode"] != copies[1]["mode"] and chunk.name.startswith(
                ("vkCmdCopyImage", "vkCmdResolveImage", "vkCmdBlitImage", "vkCmdCopyBuffer")):
            _copy(chunk, copies, inventory)
    except (AttributeError, IndexError, KeyError, TypeError, RuntimeError, ValueError, OverflowError):
        # Keep the action name and ordinary usage evidence on unsupported API/driver versions.
        return
