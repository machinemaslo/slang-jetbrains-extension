"""Event-local numerical inspection. No native handles escape a request."""

import hashlib
import renderdoc as rd
from bindings import constant_source, direct_heap, register_name, root_layout, KINDS, REGISTERS
from rd_replay import Failure, actions, measured


def row(event, *cells):
    return dict(event=event, cells=[str(value)[:4096] for value in cells])


def require(condition):
    if not condition:
        raise Failure("UNSUPPORTED", "resource inspection")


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


def vk_layout(c, compute, add, slot_info=None, resources=None):
    """Include declared slots even when no descriptor set was bound at this event."""
    state = c.GetVulkanPipelineState()
    pipe = state.compute if compute else state.graphics
    layouts = [pipe.pipelineComputeLayoutResourceId] if compute else [
        pipe.pipelinePreRastLayoutResourceId, pipe.pipelineFragmentLayoutResourceId]
    chunks = c.GetStructuredFile().chunks
    if resources is None:
        resources = {str(r.resourceId): r for r in c.GetResources()}

    def creation(resource, command):
        desc = resources.get(str(resource))
        if desc:
            for i in desc.initialisationChunks:
                chunk = chunks[i]
                if chunk.name == command:
                    return chunk.FindChild("CreateInfo")
        return None

    def children(info, name, limit):
        array = info.FindChild(name) if info else None
        if array:
            for i in range(min(limit, array.NumChildren())):
                yield array.GetChild(i)

    def flags(item):
        return item.FindChild("stageFlags").AsString().replace("VK_SHADER_STAGE_", "").replace("_BIT", "")

    seen = set()
    remaining = 512
    for layout in dict.fromkeys(map(str, layouts)):
        info = creation(layout, "vkCreatePipelineLayout")
        for item in children(info, "pPushConstantRanges", 64):
            offset = item.FindChild("offset").AsInt()
            size = item.FindChild("size").AsInt()
            add(f"PushConstants +{offset}", f"{size} B", flags(item))
        for index, handle in enumerate(children(info, "pSetLayouts", 64)):
            key = index, str(handle.AsResourceId())
            if key in seen:
                continue
            seen.add(key)
            desc = creation(key[1], "vkCreateDescriptorSetLayout")
            add(f"Set {index}", key[1])
            for item in children(desc, "pBindings", remaining):
                slot = item.FindChild("binding").AsInt()
                count = item.FindChild("descriptorCount").AsInt()
                kind = item.FindChild("descriptorType").AsString().replace("VK_DESCRIPTOR_TYPE_", "")
                size = f"{count} B" if kind.startswith("INLINE_UNIFORM_BLOCK") else str(count)
                add(f"Set {index} · Binding {slot}", f"{kind}[{size}]", flags(item))
                if slot_info is not None:
                    slot_info.append(dict(space=index, slot=slot, kind=kind, count=count))
                remaining -= 1
    for index, bound in enumerate(pipe.descriptorSets[:64]):
        if bound.pushDescriptor:
            add(f"Set {index}", "PushDescriptor")
        buffer = getattr(bound, "descriptorBufferIndex", -1)
        if 0 <= buffer < len(pipe.descriptorBuffers):
            desc = pipe.descriptorBuffers[buffer]
            add(f"Set {index} · DescriptorBuffer", desc.buffer, f"+{desc.offset + bound.descriptorBufferByteOffset}",
                f"embeddedSamplers={bound.descriptorBufferEmbeddedSamplers}")
        for offset in bound.dynamicOffsets[:64]:
            add(f"Set {index} · DynamicOffset", offset.descriptorByteOffset, f"+{offset.dynamicBufferByteOffset}")
        if bound.descriptorSetResourceId != rd.ResourceId.Null():
            add(f"Set {index} · VkDescriptorSet", bound.descriptorSetResourceId, bound.layoutResourceId)


def descriptor_parts(d):
    if d.textureType.name != "Unknown":
        return d.type.name, d.resource, d.view, f"mip={d.firstMip}", f"layer={d.firstSlice}"
    return d.type.name, d.resource, f"offset={d.byteOffset}", f"bytes={d.byteSize}"


def other_descriptors(c, compute, shown, add):
    state = c.GetVulkanPipelineState()
    pipe = state.compute if compute else state.graphics
    stores = {str(s.resourceId): s for s in c.GetDescriptorStores()}
    remaining = 512
    for index, bound in enumerate(pipe.descriptorSets[:64]):
        store = stores.get(str(bound.descriptorSetResourceId))
        if not store or not store.descriptorCount or not store.descriptorByteSize or not remaining:
            continue
        span = rd.DescriptorRange()
        span.offset = store.firstDescriptorOffset
        span.descriptorSize = store.descriptorByteSize
        span.count = min(remaining, store.descriptorCount)
        remaining -= span.count
        locations = c.GetDescriptorLocations(store.resourceId, [span])
        descriptors = c.GetDescriptors(store.resourceId, [span])
        samplers = c.GetSamplerDescriptors(store.resourceId, [span])
        for i, (loc, d) in enumerate(zip(locations, descriptors)):
            if (str(store.resourceId), span.offset + i * span.descriptorSize) in shown:
                continue
            key = f"Set {index} · Binding {loc.logicalBindName or loc.fixedBindNumber}"
            if d.type.name != "Unknown":
                add(key, *descriptor_parts(d))
            if i < len(samplers) and samplers[i].object != rd.ResourceId.Null():
                add(key, "Sampler", samplers[i].object)


def table_descriptors(c, state, add):
    """Inspect only bound table spans, never an entire shader-visible heap."""
    stores = {str(s.resourceId): s for s in c.GetDescriptorStores()}
    remaining = 512
    for i, param in enumerate(state.rootSignature.parameters[:64]):
        store = stores.get(str(param.heap))
        if not store or not store.descriptorByteSize:
            continue
        for item in param.tableRanges[:512]:
            if not remaining:
                return
            span = rd.DescriptorRange()
            span.descriptorSize = store.descriptorByteSize
            start = param.heapByteOffset + item.tableByteOffset
            offset = start - store.firstDescriptorOffset
            if offset < 0 or offset % span.descriptorSize:
                continue
            available = store.descriptorCount - offset // span.descriptorSize
            count = min(item.count, remaining, available)
            if count <= 0 or start > 0xffffffff:
                continue
            span.offset = start
            span.count = count
            remaining -= count
            prefix = REGISTERS.get(item.category.name)
            if not prefix:
                continue
            sampler = prefix == "s"
            getter = c.GetSamplerDescriptors if sampler else c.GetDescriptors
            for j, d in enumerate(getter(param.heap, [span])):
                key = f"Root[{i}] · {register_name(prefix, item.baseRegister + j, item.space)}"
                if sampler:
                    add(key, "Sampler", d.filter.minify.name, d.addressU.name, d.addressV.name, d.addressW.name)
                elif d.type.name != "Unknown":
                    add(key, *descriptor_parts(d))


def constant_values(c, pipe, shader, stage, index, block, descriptor, label, add):
    if not 0 < block.byteSize <= 65536:
        return
    if block.bufferBacked and not descriptor.flags & rd.DescriptorFlags.InlineData and (
            descriptor.resource == rd.ResourceId.Null() or descriptor.byteSize < block.byteSize):
        return
    pipeline_id = pipe.GetComputePipelineObject() if stage == rd.ShaderStage.Compute else pipe.GetGraphicsPipelineObject()
    values = c.GetCBufferVariableContents(pipeline_id, shader.resourceId, stage, shader.entryPoint, index,
                                         descriptor.resource, descriptor.byteOffset, block.byteSize)
    types = {"Float": "f32v", "Double": "f64v", "SInt": "s32v", "UInt": "u32v", "Bool": "u32v",
             "SShort": "s16v", "UShort": "u16v", "SLong": "s64v", "ULong": "u64v",
             "SByte": "s8v", "UByte": "u8v"}
    remaining = 128

    def visit(items, prefix, depth):
        nonlocal remaining
        for item in items:
            if remaining <= 0 or depth > 6:
                return
            remaining -= 1
            path = prefix + ("" if item.name.startswith("[") else ".") + item.name
            if item.members:
                visit(item.members, path, depth + 1)
                continue
            kind = item.type.name
            count = item.rows * item.columns
            if kind in types and 0 < count <= 16:
                data = getattr(item.value, types[kind])[:count]
                add(path, kind, ", ".join(map(str, data)))

    visit(values, label, 0)


def pipeline(c, action, result):
    pipe = c.GetPipelineState()
    rows = []

    def add(key, *parts):
        if len(rows) < 2048:
            rows.append(dict(group=group, label=key[:4096], values=[str(part)[:4096] for part in parts]))

    group = "state"
    def fields(key, state, names):
        for name in names.split():
            value = getattr(state, name)
            add(f"{key} · {name}", getattr(value, "name", value))

    if action.flags & rd.ActionFlags.Drawcall:
        add("Draw", f"numIndices={action.numIndices}", f"numInstances={action.numInstances}",
            pipe.GetPrimitiveTopology().name)
        group = "raster"
        fields("Viewport[0]", pipe.GetViewport(0), "x y width height minDepth maxDepth")
        fields("Scissor[0]", pipe.GetScissor(0), "x y width height")
        fields("RasterState", pipe.GetRasterState(), "fillMode cullMode frontCCW")
        group = "depth"
        fields("DepthTest", pipe.GetDepthTestState(), "depthEnable depthWrites depthFunction")
        add("StencilTest", pipe.IsStencilTestEnabled())
        if pipe.IsStencilTestEnabled():
            for side, face in zip(("Front", "Back"), pipe.GetStencilFaces()):
                fields("Stencil" + side, face, "function failOperation depthFailOperation passOperation "
                                               "reference compareMask writeMask")
        group = "blend"
        for i, blend in enumerate(pipe.GetColorBlends()):
            fields(f"Blend[{i}]", blend, "enabled writeMask logicOperationEnabled")
            if blend.enabled:
                fields(f"Color[{i}]", blend.colorBlend, "source destination operation")
                fields(f"Alpha[{i}]", blend.alphaBlend, "source destination operation")
        group = "targets"
        for i, target in enumerate(pipe.GetOutputTargets()):
            add(f"SV_Target{i}", target.resource, target.format.Name(), target.firstMip, target.firstSlice)
        add("DepthStencil", pipe.GetDepthTarget().resource)
    if action.flags & rd.ActionFlags.Dispatch:
        result["groups"] = list(action.dispatchDimension)
    if action.flags & (rd.ActionFlags.Copy | rd.ActionFlags.Resolve):
        for name in ("copySource", "copyDestination"):
            sub = getattr(action, name + "Subresource")
            add(name, getattr(action, name), f"mip={sub.mip}", f"slice={sub.slice}")
        return rows
    if not action.flags & (rd.ActionFlags.Drawcall | rd.ActionFlags.Dispatch | rd.ActionFlags.MeshDispatch):
        add("Action", action.GetName(c.GetStructuredFile()))
        return rows
    layout = []
    if pipe.IsCaptureVK():
        group = "layout"
        try:
            vk_layout(c, bool(action.flags & rd.ActionFlags.Dispatch), add, layout)
        except (AttributeError, IndexError, TypeError, RuntimeError):
            pass  # Older captures may lack structured layout creation records.
    elif pipe.IsCaptureD3D12():
        group = "layout"
        state = c.GetD3D12PipelineState()
        layout = root_layout(state, add)
        for i, param in enumerate(state.rootSignature.parameters[:64]):
            if param.constants:
                group = "constants"
                add(f"Root[{i}] · RootConstants", bytes(param.constants[:256]).hex(" "))
            elif not param.tableRanges and param.descriptor.resource != rd.ResourceId.Null():
                group = "bindings"
                add(f"Root[{i}]", *descriptor_parts(param.descriptor))
        group = "bindings"
        for use, prefix, address in direct_heap(pipe):
            if len(rows) >= 1024:
                break
            add(address, KINDS[prefix], *descriptor_parts(use.descriptor))
    budget = 32
    shown = set()
    stages = ("Compute",) if action.flags & rd.ActionFlags.Dispatch else (
        "Vertex", "Hull", "Domain", "Geometry", "Pixel", "Mesh", "Task")
    for name in stages:
        stage = getattr(rd.ShaderStage, name, None)
        if stage is None or pipe.GetShader(stage) == rd.ResourceId.Null():
            continue
        shader = pipe.GetShaderReflection(stage)
        if not shader:
            continue
        group = "state"
        add(name, shader.entryPoint, shader.resourceId)
        if name == "Compute":
            result["threads"] = list(shader.dispatchThreadsDimension)
        debug = shader.debugInfo
        if (getattr(c.GetAPIProperties(), "shaderDebugging", False) and getattr(debug, "debuggable", False)
                and getattr(debug, "sourceDebugInformation", False)):
            add("Debuggable", name, shader.entryPoint)
        for kind, getter, bindings in (
                ("CBV", pipe.GetConstantBlocks, shader.constantBlocks),
                ("SRV", pipe.GetReadOnlyResources, shader.readOnlyResources),
                ("UAV", pipe.GetReadWriteResources, shader.readWriteResources),
                ("Sampler", pipe.GetSamplers, shader.samplers)):
            for use in getter(stage, False)[:256]:
                index = use.access.index
                if not 0 <= index < len(bindings):
                    continue
                binding = bindings[index]
                d = use.descriptor
                group = "bindings"
                label = f"{name} · {binding.name or kind}"
                source = constant_source(pipe, binding, d, layout, stage) if kind == "CBV" else ""
                if source:
                    group = "constants"
                    label = f"{source} · {label}"
                    add(label, f"{binding.byteSize} B")
                    if source == "PushConstants":
                        raw = c.GetVulkanPipelineState().pushconsts
                        add(f"{label} +0", bytes(raw[:min(binding.byteSize, 256)]).hex(" "))
                else:
                    shown.add((str(use.access.descriptorStore), use.access.byteOffset))
                    label += f"[{use.access.arrayElement}]"
                    key = f"{name} · {binding.fixedBindSetOrSpace}:{binding.fixedBindNumber}[{use.access.arrayElement}]"
                    if pipe.IsCaptureD3D12():
                        prefix = {"SRV": "t", "UAV": "u", "CBV": "b", "Sampler": "s"}[kind]
                        address = register_name(prefix, binding.fixedBindNumber, binding.fixedBindSetOrSpace)
                        key = f"{name} · {address}[{use.access.arrayElement}]"
                    if kind == "Sampler":
                        add(key, binding.name, kind, use.sampler.object)
                    else:
                        add(key, binding.name, *descriptor_parts(d))
                        if use.sampler.object != rd.ResourceId.Null():
                            add(key, "Sampler", use.sampler.object)
                if kind == "CBV" and budget > 0 and not use.access.staticallyUnused:
                    budget -= 1
                    group = "constants"
                    try:
                        if (not binding.compileConstants and binding.bufferBacked and
                                d.resource != rd.ResourceId.Null() and 0 < d.byteSize <= 65536):
                            data = measured("readback", c.GetBufferData, d.resource, d.byteOffset, min(256, d.byteSize))
                            add(f"{label} +0", data.hex(" "))
                        constant_values(c, pipe, shader, stage, index, binding, d, label, add)
                    except (AttributeError, IndexError, TypeError, RuntimeError):
                        pass
    if pipe.IsCaptureVK():
        group = "bindings"
        try:
            other_descriptors(c, bool(action.flags & rd.ActionFlags.Dispatch), shown, add)
        except (AttributeError, IndexError, TypeError, RuntimeError):
            pass
    elif pipe.IsCaptureD3D12():
        group = "bindings"
        try:
            table_descriptors(c, state, add)
        except (AttributeError, IndexError, TypeError, RuntimeError):
            pass
    return rows


def counters(c, q, result):
    require(hasattr(c, "EnumerateCounters") and hasattr(c, "FetchCounters"))
    props = c.GetAPIProperties()
    result["device"] = f"{props.localRenderer.name} · {props.vendor.name}"
    available = c.EnumerateCounters()
    if q["kind"] == "COUNTERS":
        result["rows"] = [row(int(i), c.DescribeCounter(i).name, c.DescribeCounter(i).unit.name) for i in available]
        return

    # Pipeline and texture inspection never need the statistics module.
    import math
    import statistics

    counter = next((rd.GPUCounter(int(i)) for i in available if int(i) == q["counter"]), None)
    require(counter is not None)
    desc = c.DescribeCounter(counter)
    field = {("Float", 8): "d", ("Float", 4): "f", ("UInt", 8): "u64",
             ("UInt", 4): "u32"}.get((desc.resultType.name, desc.resultByteWidth))
    require(field)
    samples = {}
    for _ in range(3):
        for sample in measured("readback", c.FetchCounters, [counter]):
            value = getattr(sample.value, field)
            if sample.counter == counter and math.isfinite(value) and value >= 0:
                samples.setdefault(sample.eventId, []).append(value)
    for event, values_ in sorted(samples.items()):
        result["rows"].append(row(event, desc.name, desc.unit.name, len(values_),
                                  statistics.median(values_), min(values_), max(values_)))


def execute(request, work, c):
    q = request["query"]
    result = dict(version=1, rows=[])
    if q["kind"] in ("COUNTERS", "MEASURE"):
        first = next((a for a in actions(c) if a.flags & (rd.ActionFlags.Drawcall | rd.ActionFlags.Dispatch)), None)
        measured("seek", c.SetFrameEvent, first.eventId if first else 0, True)
        counters(c, q, result)
        return result
    timeline = sorted(actions(c), key=lambda a: a.eventId)
    events = sorted({e.eventId for a in timeline for e in a.events} | {a.eventId for a in timeline})
    previous = dict(zip(events, [0] + events))
    if q["kind"] in ("TEXELS", "PICK", "HISTORY"):
        texture_detail(c, timeline, previous, q, work, result)
        return result
    event = q["event"]
    require(event in previous)
    paired = q["kind"] == "BUFFER" and q["compare"]
    measured("seek", c.SetFrameEvent, previous[event] if q["before"] or paired else event, True)
    if q["kind"] == "PIPELINE":
        action = next((a for a in timeline if a.eventId == event), None)
        require(action)
        result["version"] = 2
        result["properties"] = pipeline(c, action, result)
    elif q["kind"] == "BUFFER":
        b = next((b for b in c.GetBuffers() if str(b.resourceId) == q["resource"]), None)
        require(b and 0 < q["count"] <= 65536 and 0 <= q["offset"] <= b.length - q["count"])
        resource = b.resourceId
        if paired:
            require(not q["before"])
            (work / "prior.bin").write_bytes(measured("readback", c.GetBufferData, resource, q["offset"], q["count"]))
            measured("seek", c.SetFrameEvent, event, True)
        (work / "page.bin").write_bytes(measured("readback", c.GetBufferData, resource, q["offset"], q["count"]))
    else:
        raise Failure("PROTOCOL", "query")
    return result
