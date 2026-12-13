"""Capture-local evidence only. Never resolve a recorded filename on the replay machine."""

import hashlib
import json
from time import perf_counter_ns

import renderdoc as rd
from rd_replay import Failure, actions


def digest(data):
    return hashlib.sha256(data).hexdigest()


def identity(resource):
    return "" if resource == rd.ResourceId.Null() else str(resource)


def signature(params):
    return [dict(name=p.varName, semantic=p.semanticName, index=p.semanticIndex, slot=p.regIndex,
                 system=p.systemValue.name, components=p.compCount, type=p.varType.name) for p in params]


def buffer_layout(item):
    if item.isTexture:
        return {}
    element = item.variableType
    # SPIR-V storage blocks often wrap the element type in a single runtime array.
    if len(element.members) == 1 and element.members[0].type.members and element.members[0].byteOffset == 0:
        element = element.members[0].type
    if not element.members:
        return {}
    return dict(record=element.name, stride=element.arrayByteStride,
                offsets={member.name: member.byteOffset for member in element.members})


def shader_identity(shader):
    debug = shader.debugInfo
    sources = []
    for source in debug.files:
        contents = source.contents.lstrip("\ufeff").replace("\r\n", "\n")
        sources.append(dict(path=source.filename, digest=digest(contents.encode()) if contents else "",
                            text=contents if len(contents) <= 65536 else ""))
    bindings = []
    for kind, group in (("read", shader.readOnlyResources), ("storage", shader.readWriteResources),
                        ("constant", shader.constantBlocks), ("sampler", shader.samplers)):
        for item in group:
            layout = buffer_layout(item) if kind in ("read", "storage") else {}
            if kind in ("read", "storage"):
                layout["resourceKind"] = "Texture" if item.isTexture else "Buffer"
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
        item = dict(id=key, kind=kind, name=resource.name, parents=parents,
                    allocations=[p for p in parents if p in allocations])
        if key in textures:
            t = textures[key]
            item.update(width=t.width, height=t.height, depth=t.depth, layers=t.arraysize,
                        mips=t.mips, format=t.format.Name(), size=t.byteSize)
        if key in buffers:
            item.update(size=buffers[key].length)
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
                stride=descriptor.elementByteSize)


def pipeline(controller, event, uses, reflect):
    controller.SetFrameEvent(event["id"], False)
    pipe = controller.GetPipelineState()
    accesses = event["accesses"]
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
                accesses.append(access(descriptor, mode, shader, item["slot"], item["space"],
                                       evidence, identity(binding.descriptorStore), binding.arrayElement))


def extract(controller):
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
            module = shader_identity(shader)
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
        if action and any(f in flags for f in ("Drawcall", "Dispatch", "MeshDispatch")):
            pipeline(controller, event, uses, reflect)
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
    return dict(version=2, renderDoc=rd.GetVersionString(), shaders=shaders, resources=inventory,
                events=events, timings=timings)
