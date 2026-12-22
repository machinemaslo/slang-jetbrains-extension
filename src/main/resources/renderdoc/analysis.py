"""Capture-local evidence only. Never resolve a recorded filename on the replay machine."""

import hashlib
import json
import struct
from time import perf_counter_ns

import renderdoc as rd
from rd_replay import Failure, actions, measured


def digest(data):
    return hashlib.sha256(data).hexdigest()


def identity(resource):
    return "" if resource == rd.ResourceId.Null() else str(resource)


def signature(params):
    return [dict(name=p.varName, semantic=p.semanticName, index=p.semanticIndex, slot=p.regIndex,
                 system=p.systemValue.name, components=p.compCount, type=p.varType.name) for p in params]


def fields(members, prefix="", offset=0, depth=0):
    if depth > 5:
        raise ValueError()
    for member in members:
        t = member.type
        if member.bitFieldSize or not 1 <= t.elements <= 64:
            raise ValueError()
        name = prefix + member.name
        base = offset + member.byteOffset
        if t.members:
            for index in range(t.elements):
                path = name if t.elements == 1 else f"{name}[{index}]"
                yield from fields(t.members, path + ".", base + index * t.arrayByteStride, depth + 1)
        else:
            yield dict(name=name, offset=base, scalar=t.baseType.name, rows=t.rows, columns=t.columns,
                       elements=t.elements, arrayStride=t.arrayByteStride, matrixStride=t.matrixByteStride,
                       rowMajor=t.RowMajor())


def buffer_layout(item):
    if item.isTexture:
        return {}
    element = item.variableType
    # SPIR-V storage blocks often wrap the element type in a single runtime array.
    if len(element.members) == 1 and element.members[0].type.members and element.members[0].byteOffset == 0:
        element = element.members[0].type
    if not element.members:
        return {}
    return record_layout(element.name, element.arrayByteStride, element.members)


def record_layout(name, stride, variables):
    try:
        from itertools import islice
        members = list(islice(fields(variables), 129))
    except (AttributeError, ValueError):
        members = []
    return dict(record=name, stride=stride, fields=members if len(members) <= 128 else [],
                offsets={member.name: member.byteOffset for member in variables})


def storage_directions(raw):
    """Direct SPIR-V storage pointers only. Anything escaping the chain stays RW."""
    if len(raw) < 20 or len(raw) > 1024 * 1024 or len(raw) % 4:
        return {}
    words = struct.unpack("<%dI" % (len(raw) // 4), raw)
    if words[0] != 0x07230203:
        return {}
    slots, spaces, roots, modes = {}, {}, {}, {}
    image_types, image_pointers, images = set(), set(), set()
    entries = functions = 0
    i = 5
    while i < len(words):
        size, op = words[i] >> 16, words[i] & 65535
        if not size or i + size > len(words):
            return {}
        args = words[i + 1:i + size]
        i += size
        if op == 15:  # OpEntryPoint
            entries += 1
        elif op == 14 and args and args[0] != 0:  # Non-logical addressing
            return {}
        elif op == 71 and len(args) == 3:  # OpDecorate
            if args[1] == 33:
                slots[args[0]] = args[2]
            elif args[1] == 34:
                spaces[args[0]] = args[2]
        elif op == 25 and len(args) >= 8 and args[6] == 2:  # OpTypeImage, storage
            image_types.add(args[0])
        elif op == 32 and len(args) == 3 and args[1] == 0 and args[2] in image_types:
            image_pointers.add(args[0])
        elif op == 59 and len(args) >= 3 and args[0] in image_pointers:
            images.add(args[1])
            roots[args[1]] = args[1]
            modes[args[1]] = set()
        elif op == 59 and len(args) >= 3 and args[2] == 12:  # StorageBuffer
            roots[args[1]] = args[1]
            modes[args[1]] = set()
        elif op == 54:  # OpFunction
            functions += 1
        elif functions:
            if op == 95:  # OpImageFetch: its literal operand mask is not a pointer ID.
                continue
            if op == 245:  # OpPhi can reference pointers defined later.
                return {}
            if op in (65, 66) and len(args) >= 3 and args[2] in roots:
                roots[args[1]] = roots[args[2]]
            elif op == 61 and len(args) >= 3 and args[2] in roots:
                root = roots[args[2]]
                if root in images:  # Loading the image handle is not a texel read.
                    roots[args[1]] = root
                else:
                    modes[root].add("READ")
            elif op == 98 and len(args) >= 4 and roots.get(args[2]) in images:
                modes[roots[args[2]]].add("READ")
            elif op == 99 and len(args) >= 3 and roots.get(args[0]) in images:
                modes[roots[args[0]]].add("WRITE")
            elif op == 62 and len(args) >= 2 and args[0] in roots and args[1] not in roots:
                modes[roots[args[0]]].add("WRITE")
            else:
                for arg in args:
                    if arg in roots:
                        modes[roots[arg]].add("MODIFY")
    if entries != 1 or functions != 1:
        return {}
    result = {}
    for root, uses in modes.items():
        if root not in spaces or root not in slots:
            return {}
        key = spaces[root], slots[root]
        result[key] = next(iter(uses)) if len(uses) == 1 and key not in result else "MODIFY"
    return result


def shader_identity(shader, controller=None):
    debug = shader.debugInfo
    sources = []
    for source in debug.files:
        contents = source.contents.lstrip("\ufeff").replace("\r\n", "\n")
        sources.append(dict(path=source.filename, digest=digest(contents.encode()) if contents else "",
                            text=contents if len(contents) <= 65536 else ""))
    bindings = []
    directions = storage_directions(shader.rawBytes) if shader.readWriteResources else {}
    dxil = shader.encoding.name == "DXIL"
    if dxil and shader.readWriteResources and controller and len(shader.rawBytes) <= 2 * 1024 * 1024:
        from dxil import directions as dxil_directions
        try:
            directions = dxil_directions(controller.DisassembleShader(rd.ResourceId.Null(), shader, "DXC DXIL"))
        except (AttributeError, RuntimeError, TypeError):
            directions = {}
    for kind, group in (("read", shader.readOnlyResources), ("storage", shader.readWriteResources),
                        ("constant", shader.constantBlocks), ("sampler", shader.samplers)):
        for item in group:
            layout = buffer_layout(item) if kind in ("read", "storage") else {}
            if kind == "constant" and item.bufferBacked and not item.compileConstants and 0 < item.byteSize <= 65536:
                # Only reflection here. Read the bound bytes on demand with the normal buffer query.
                layout = record_layout(item.name, item.byteSize, item.variables)
            if kind in ("read", "storage"):
                layout["resourceKind"] = "Texture" if item.isTexture else "Buffer"
            if kind == "storage" and item.bindArraySize == 1:
                layout["direction"] = directions.get((item.fixedBindSetOrSpace, item.fixedBindNumber), "MODIFY")
            bindings.append(dict(kind=kind, name=item.name, space=item.fixedBindSetOrSpace,
                                 slot=item.fixedBindNumber, count=item.bindArraySize, **layout))
    location = debug.entryLocation
    return dict(binary=digest(shader.rawBytes) if shader.rawBytes else "", encoding=shader.encoding.name,
                stage=shader.stage.name, entry=shader.entryPoint, sourceEntry=debug.entrySourceName,
                sourceIndex=debug.editBaseFile if debug.editBaseFile >= 0 else location.fileIndex,
                line=location.lineStart, sources=sources, compiler=debug.compiler.name,
                options=[f.name + "=" + f.value for f in debug.compileFlags.flags],
                inputs=signature(shader.inputSignature), outputs=signature(shader.outputSignature),
                bindings=bindings)


def describe(controller):
    textures = {str(t.resourceId): t for t in controller.GetTextures()}
    buffers = {str(b.resourceId): b for b in controller.GetBuffers()}
    resources = controller.GetResources()
    allocations = {str(r.resourceId) for r in resources if r.type.name == "Memory"}
    inventory = []
    usages = {}
    for resource in resources:
        key = str(resource.resourceId)
        kind = resource.type.name
        if kind not in ("Texture", "Buffer", "View", "Memory", "DescriptorStore", "SwapchainImage"):
            continue
        parents = [str(p) for p in resource.parentResources]
        item = dict(id=key, kind=kind, name=resource.name, autogenerated=getattr(resource, "autogeneratedName", False),
                    parents=parents,
                    allocations=[p for p in parents if p in allocations])
        if key in textures:
            t = textures[key]
            item.update(width=t.width, height=t.height, depth=t.depth, layers=t.arraysize,
                        mips=t.mips, format=t.format.Name(), size=t.byteSize)
        if key in buffers:
            item.update(size=buffers[key].length)
        if kind == "Memory":
            for index in resource.initialisationChunks:
                chunk = controller.GetStructuredFile().chunks[index]
                if chunk.name == "vkAllocateMemory":
                    size = chunk.FindChildRecursively("allocationSize")
                    if size:
                        item["size"] = max(0, size.AsInt())
                        break
        inventory.append(item)
        if key in textures or key in buffers:
            for use in controller.GetUsage(resource.resourceId):
                usages.setdefault(use.eventId, {}).setdefault(key, set()).add(use.usage.name)
    return inventory, usages


def region(descriptor):
    return dict(mip=descriptor.firstMip, mips=descriptor.numMips, layer=descriptor.firstSlice,
                layers=descriptor.numSlices, offset=descriptor.byteOffset,
                size=descriptor.byteSize if descriptor.byteSize < (1 << 63) else 0)


def access(descriptor, mode, shader, slot, space, evidence, store="", element=0):
    return dict(resource=identity(descriptor.resource), view=identity(descriptor.view), region=region(descriptor),
                mode=mode, shader=shader, slot=slot, space=space, evidence=evidence, store=store, element=element,
                stride=descriptor.elementByteSize, component=descriptor.format.compType.name)


def remember_sampler(samplers, port, descriptor, name):
    """Keep the original min/mag/mip and U/V/W ordering when the modes differ."""
    try:
        if len(samplers) >= 64 or len(samplers.get(port, ())) >= 3 or descriptor.object == rd.ResourceId.Null():
            return

        def modes(*items):
            return items[0] if len(set(items)) == 1 else "/".join(items)

        filtering = modes(descriptor.filter.minify.name, descriptor.filter.magnify.name, descriptor.filter.mip.name)
        address = modes(descriptor.addressU.name, descriptor.addressV.name, descriptor.addressW.name)
        samplers.setdefault(port, set()).add(f"{name[:64]} · {filtering} · {address}")
    except (AttributeError, RuntimeError):
        return


class GraphInputs:
    """Bounded graph summaries collected at the existing event seek."""

    def __init__(self, controller):
        self.controller = controller
        self.layouts = {}
        self.resources = None
        self.remaining = 1024 * 1024

    def vulkan_layout(self, event, compute):
        from detail import vk_layout
        c = self.controller
        state = c.GetVulkanPipelineState()
        pipeline_id = event["pipeline"]
        if pipeline_id not in self.layouts:
            if self.resources is None:
                self.resources = {str(r.resourceId): r for r in c.GetResources()}
            slots = []
            vk_layout(c, compute, lambda *args: None, slots, self.resources)
            self.layouts[pipeline_id] = slots
        sets = (state.compute if compute else state.graphics).descriptorSets
        bound = {i for i, s in enumerate(sets) if s.descriptorSetResourceId != rd.ResourceId.Null() or
                 s.pushDescriptor or getattr(s, "descriptorBufferIndex", -1) >= 0}
        return [dict(item, status="setBound" if item["space"] in bound else "declared")
                for item in self.layouts[pipeline_id]]

    def collect(self, pipe, event, compute, reflected, uses, samplers):
        if not (pipe.IsCaptureVK() or pipe.IsCaptureD3D12()):
            return
        from bindings import RootPorts, root_layout, constant_source, direct_heap, KINDS
        from detail import constant_values
        c = self.controller
        roots = None
        if pipe.IsCaptureD3D12():
            layout = root_layout(c.GetD3D12PipelineState(), lambda *args: None)
            roots = RootPorts(layout)
        else:
            layout = self.vulkan_layout(event, compute)
        stages = {key: stage for stage, key in reflected}
        used = set()

        def attach(target, stage, prefix, space, slot, element=0):
            if roots:
                roots.attach(target, stage, prefix, space, slot, element)
            else:
                used.add((space, slot))

        for a in event["accesses"]:
            if roots and a.get("evidence") == "Unbound":
                prefix = "u" if a["store"] == "MODIFY" else "t"
                attach(a, stages[a["shader"]], prefix, a["space"], a["slot"], a["element"])
                continue
            if a.get("space", -1) >= 0 and a["mode"] in ("READ", "WRITE", "MODIFY"):
                prefix = "u" if a["evidence"].endswith("_RWResource") else "t"
                attach(a, stages[a["shader"]], prefix, a["space"], a["slot"], a["element"])
        blocks = []
        for stage, key in reflected:
            shader = pipe.GetShaderReflection(stage)
            if not shader:
                continue
            for use in pipe.GetSamplers(stage, True):
                index = use.access.index
                if use.access.staticallyUnused or not 0 <= index < len(shader.samplers):
                    continue
                binding = shader.samplers[index]
                target = {}
                space, slot = binding.fixedBindSetOrSpace, binding.fixedBindNumber
                attach(target, stage, "s", space, slot, use.access.arrayElement)
                port = (target.get("groupIndex", space), target.get("portIndex", slot))
                name = binding.name + (f"[{use.access.arrayElement}]" if binding.bindArraySize != 1 else "")
                remember_sampler(samplers, port, use.sampler, name)
            for use in pipe.GetConstantBlocks(stage, True):
                index = use.access.index
                if use.access.staticallyUnused or not 0 <= index < len(shader.constantBlocks):
                    continue
                block = shader.constantBlocks[index]
                d = use.descriptor
                source = constant_source(pipe, block, d, layout, stage)
                space, slot = block.fixedBindSetOrSpace, block.fixedBindNumber
                if not source:
                    history = uses.get(str(d.resource), ())
                    prefix = ("VS", "HS", "DS", "GS", "PS", "CS", "TS", "MS")[int(stage)]
                    evidence = prefix + "_Constants"
                    if evidence not in history:
                        evidence = "All_Constants"
                    if evidence in history and d.resource != rd.ResourceId.Null():
                        item = access(d, "READ", key, slot, space, evidence, identity(use.access.descriptorStore),
                                      use.access.arrayElement)
                        attach(item, stage, "b", space, slot, use.access.arrayElement)
                        event["accesses"].append(item)
                    continue
                if source not in ("PushConstants", "InlineUniform", "RootConstants") or len(blocks) >= 8:
                    continue
                if self.remaining <= 0 or not 0 < block.byteSize <= 65536:
                    continue
                if source != "PushConstants" and not d.byteSize:
                    continue
                offsets = {v.name: v.byteOffset for v in block.variables}
                values = []

                def field(path, kind, value):
                    name = path.lstrip(".")
                    if len(values) < 32:
                        values.append(dict(name=name[:128], scalar=kind, value=value[:256], offset=offsets.get(name, -1)))

                constant_values(c, pipe, shader, stage, index, block, d, "", field)
                item = dict(shader=key, name=block.name, size=block.byteSize, fields=values, source=source)
                if source != "PushConstants":
                    item.update(space=space, slot=slot)
                    attach(item, stage, "b", space, slot)
                blocks.append(item)
        if roots:
            slots = roots.slots()
            keys = dict(reflected)
            for use, prefix, address in direct_heap(pipe):
                a = use.access
                d = use.descriptor
                if a.stage not in keys or len(slots) >= 512:
                    continue
                port = len(slots)
                slots.append(dict(space=65, slot=port, category="heap", address=address,
                                  kind=KINDS[prefix], status="accessed"))
                if prefix == "s":
                    remember_sampler(samplers, (65, port), use.sampler, address)
                    continue
                if d.resource == rd.ResourceId.Null():
                    slots[-1]["status"] = "unbound"
                    continue
                suffix = {"b": "_Constants", "t": "_Resource", "u": "_RWResource"}[prefix]
                stage = ("VS", "HS", "DS", "GS", "PS", "CS", "TS", "MS")[int(a.stage)]
                history = uses.get(str(d.resource), ())
                evidence = stage + suffix if stage + suffix in history else "All" + suffix
                if evidence in history:
                    item = access(d, "MODIFY" if prefix == "u" else "READ", keys[a.stage], -1, -1,
                                  evidence, identity(a.descriptorStore))
                    item.update(groupIndex=65, portIndex=port, address=address)
                    event["accesses"].append(item)
        else:
            slots = layout
            for item in slots:
                if (item["space"], item["slot"]) in used:
                    item["status"] = "accessed"
        if len(slots) > 64:
            slots.sort(key=lambda s: s["status"] != "accessed")
        for item in slots[:64]:
            states = samplers.get((item["space"], item["slot"]))
            if states:
                item["sampler"] = " · ".join(sorted(states)[:3])[:512]
        extra = dict(push=blocks, descriptors=slots[:64])
        self.remaining -= len(json.dumps(extra))
        if self.remaining >= 0:
            event.update(extra)


def pipeline(controller, event, uses, reflect, inputs):
    measured("seek", controller.SetFrameEvent, event["id"], False)
    pipe = controller.GetPipelineState()
    accesses = event["accesses"]
    reflected = []
    samplers = {}
    locations = []
    if pipe.IsCaptureVK() and "Drawcall" in event["flags"]:
        current = controller.GetVulkanPipelineState().currentPass.renderpass
        event.update(renderPass=identity(current.resourceId), dynamic=current.dynamic, subpass=current.subpass)
        locations = list(current.colorAttachmentLocations)
    compute = "Dispatch" in event["flags"]
    event["pipeline"] = identity(pipe.GetComputePipelineObject() if compute else pipe.GetGraphicsPipelineObject())
    stages = ("Compute",) if compute else (
        "Vertex", "Hull", "Domain", "Geometry", "Pixel", "Task", "Mesh")
    for name in stages:
        stage = getattr(rd.ShaderStage, name, None)
        if stage is None or pipe.GetShader(stage) == rd.ResourceId.Null():
            continue
        reflection = reflect(pipe, stage, event["pipeline"])
        if not reflection:
            continue
        shader, outputs, reads, storage = reflection
        reflected.append((stage, shader))
        event["shaders"].append(shader)
        # ResourceUsage names are API-independent even when the pipeline labels PS as FS.
        prefix = dict(Vertex="VS", Hull="HS", Domain="DS", Geometry="GS", Pixel="PS",
                      Compute="CS", Task="TS", Mesh="MS")[name]
        if name == "Pixel":
            blends = pipe.GetColorBlends()
            for index, target in enumerate(pipe.GetOutputTargets()):
                slot = locations[index] if index < len(locations) else index
                if "ColorTarget" in uses.get(str(target.resource), ()):
                    blend = blends[index] if index < len(blends) else None
                    if blend and not blend.writeMask:
                        accesses.append(access(target, "OTHER", "", slot, -1, "ColorTarget"))
                        continue
                    output = access(target, "WRITE", shader if slot in outputs else "", slot, -1, "ColorTarget")
                    output["component"] = target.format.compType.name
                    output["partial"] = not blend or blend.enabled or blend.logicOperationEnabled or blend.writeMask != 15
                    accesses.append(output)
            depth = pipe.GetDepthTarget()
            if "DepthStencilTarget" in uses.get(str(depth.resource), ()):
                accesses.append(access(depth, "MODIFY", shader, -1, -1, "DepthStencilTarget"))
        for mode, getter, bindings, suffix in (
                ("READ", pipe.GetReadOnlyResources, reads, "_Resource"),
                ("MODIFY", pipe.GetReadWriteResources, storage, "_RWResource")):
            for used in getter(stage, True):
                binding = used.access
                descriptor = used.descriptor
                if binding.staticallyUnused or not 0 <= binding.index < len(bindings):
                    continue
                item = bindings[binding.index]
                if mode == "READ" and pipe.IsCaptureVK() and getattr(used, "sampler", None) is not None:
                    # In a combined image/sampler descriptor the state accompanies the image access.
                    label = item["name"] + (f"[{binding.arrayElement}]" if item["count"] != 1 else "")
                    remember_sampler(samplers, (item["space"], item["slot"]), used.sampler, label)
                if descriptor.resource == rd.ResourceId.Null():
                    accesses.append(dict(resource="unbound", mode="OTHER", evidence="Unbound",
                                         shader=shader, space=item["space"], slot=item["slot"],
                                         element=binding.arrayElement, store=mode))
                    continue
                history = uses.get(str(descriptor.resource), ())
                evidence = prefix + suffix
                if evidence not in history:
                    evidence = "All" + suffix
                if evidence not in history:
                    continue
                direction = item.get("direction", mode)
                record = access(descriptor, direction, shader, item["slot"], item["space"],
                                evidence, identity(binding.descriptorStore), binding.arrayElement)
                if direction == "WRITE":
                    record["partial"] = True  # Stores do not prove full coverage.
                accesses.append(record)
    try:
        inputs.collect(pipe, event, compute, reflected, uses, samplers)
    except (AttributeError, IndexError, TypeError, RuntimeError):
        pass  # Older bindings may lack API-specific layout state.


def extract(controller):
    from transfers import describe_transfer

    start = perf_counter_ns()
    timings = {"shaders": 0}
    shaders = {}
    registered = {}
    reflected = {}
    seen = set()
    module_bytes = 0

    def register(shader, pipeline=""):
        nonlocal module_bytes
        entry = (str(shader.resourceId), shader.stage.name, shader.entryPoint)
        seen.add(entry)
        key = entry + (pipeline,)
        if key not in registered:
            module = shader_identity(shader, controller)
            encoded = json.dumps(module, sort_keys=True).encode()
            code = digest(encoded)
            if code not in shaders:
                module_bytes += len(encoded)
                if module_bytes > 8 * 1024 * 1024:
                    raise Failure("HELPER", "shader size limit")
            shaders[code] = module
            registered[key] = code
        return registered[key]

    def reflect(pipe, stage, pipeline_id):
        key = (str(pipe.GetShader(stage)), stage.name, pipe.GetShaderEntryPoint(stage), pipeline_id)
        if key not in reflected:
            before = perf_counter_ns()
            reflection = pipe.GetShaderReflection(stage)
            if not reflection:
                reflected[key] = None
            else:
                code = register(reflection, pipeline_id)
                module = shaders[code]
                outputs = {p["slot"] for p in module["outputs"] if p["system"] == "ColorOutput"}
                reads = [b for b in module["bindings"] if b["kind"] == "read"]
                storage = [b for b in module["bindings"] if b["kind"] == "storage"]
                # Only keep plain values across SetFrameEvent, not native pipeline handles.
                reflected[key] = code, outputs, reads, storage
            timings["shaders"] += perf_counter_ns() - before
        return reflected[key]

    inventory, usages = describe(controller)
    by_id = {row["id"]: row for row in inventory}
    structured = controller.GetStructuredFile()
    inputs = GraphInputs(controller)
    timeline = {a.eventId: a for a in actions(controller)}
    events = []
    if len(timeline) + len(usages) > 200000:
        raise Failure("HELPER", "event limit")
    budget = 8 * 1024 * 1024
    for eid in sorted(timeline.keys() | usages.keys()):
        action = timeline.get(eid)
        uses = usages.get(eid, {})
        flags = [name for name in ("Drawcall", "Dispatch", "Indirect", "MeshDispatch", "DispatchRay",
                                   "BeginPass", "EndPass", "Copy", "Resolve", "Clear", "PassBoundary")
                 if action and action.flags & getattr(rd.ActionFlags, name, 0)]
        event = dict(id=eid, flags=flags, accesses=[], shaders=[])
        if action and flags:
            parent = getattr(action, "parent", None)
            if parent and parent.flags & rd.ActionFlags.PushMarker and parent.customName:
                event["marker"] = " ".join(parent.customName.split())[:128]
        if action and any(f in flags for f in ("Drawcall", "Dispatch", "MeshDispatch")):
            pipeline(controller, event, uses, reflect, inputs)
        handled = {(a["resource"], a["evidence"]) for a in event["accesses"]}
        for key, history in uses.items():
            for usage in sorted(history):
                if (key, usage) in handled:
                    continue
                mode = "OTHER"
                if usage == "Barrier":
                    mode = "BARRIER"
                elif usage in ("CopySrc", "ResolveSrc"):
                    mode = "SOURCE"
                elif usage in ("CopyDst", "ResolveDst"):
                    mode = "DESTINATION"
                elif usage in ("Clear", "Discard", "CPUWrite", "GenMips", "ColorTarget", "DepthStencilTarget",
                               "Copy", "Resolve", "StreamOut") or usage.endswith("_RWResource"):
                    mode = "INVALIDATE"
                item = dict(resource=key, mode=mode, evidence=usage)
                if action and mode in ("SOURCE", "DESTINATION"):
                    sub = action.copySourceSubresource if mode == "SOURCE" else action.copyDestinationSubresource
                    item.update(region=dict(mip=sub.mip, mips=1, layer=sub.slice, layers=1))
                event["accesses"].append(item)
        describe_transfer(structured, action, event, by_id)
        events.append(event)
        budget -= len(json.dumps(event, separators=(",", ":")))
        if budget < 0:
            raise Failure("HELPER", "event size limit")
    before = perf_counter_ns()
    for resource in controller.GetResources():
        if resource.type == rd.ResourceType.Shader:
            for entry in controller.GetShaderEntryPoints(resource.resourceId):
                if (str(resource.resourceId), entry.stage.name, entry.name) not in seen:
                    shader = controller.GetShader(rd.ResourceId.Null(), resource.resourceId, entry)
                    if shader:
                        register(shader)
    timings["shaders"] += perf_counter_ns() - before
    timings["resources"] = perf_counter_ns() - start - timings["shaders"]
    return dict(version=10, renderDoc=rd.GetVersionString(), shaders=shaders, resources=inventory,
                events=events, timings=timings)
