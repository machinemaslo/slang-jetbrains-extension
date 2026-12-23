"""Collect accesses and bounded descriptor summaries during each pipeline seek."""

import json

import renderdoc as rd
from rd_replay import color_location, measured


def identity(resource):
    return "" if resource == rd.ResourceId.Null() else str(resource)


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
        from descriptors import vk_layout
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
        from descriptors import constant_values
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
    if pipe.IsCaptureVK() and ("Drawcall" in event["flags"] or "MeshDispatch" in event["flags"]):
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
                slot = color_location(locations, index)
                if "ColorTarget" in uses.get(str(target.resource), ()):
                    blend = blends[index] if index < len(blends) else None
                    if slot < 0 or (blend and not blend.writeMask):
                        accesses.append(access(target, "OTHER", "", slot, -1, "ColorTarget"))
                        continue
                    output = access(target, "WRITE", shader if slot in outputs else "", slot, -1, "ColorTarget")
                    output["component"] = target.format.compType.name
                    # The mask describes channels at surviving fragments, never the area rasterized.
                    output["partial"] = True
                    output["directColor"] = bool(blend and not blend.enabled and not blend.logicOperationEnabled
                                                 and blend.writeMask == 15)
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
