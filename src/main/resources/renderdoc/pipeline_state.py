"""Build the event-local pipeline property report."""

import renderdoc as rd
from bindings import KINDS, constant_source, direct_heap, register_name, root_layout
from descriptors import constant_values, descriptor_parts, other_descriptors, table_descriptors, vk_layout
from rd_replay import color_location, measured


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

    if action.flags & (rd.ActionFlags.Drawcall | rd.ActionFlags.MeshDispatch):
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
        locations = c.GetVulkanPipelineState().currentPass.renderpass.colorAttachmentLocations if pipe.IsCaptureVK() else ()
        for i, target in enumerate(pipe.GetOutputTargets()):
            slot = color_location(locations, i)
            label = f"SV_Target{slot}" if slot >= 0 else f"Attachment[{i}] · VK_ATTACHMENT_UNUSED"
            add(label, target.resource, target.format.Name(), target.firstMip, target.firstSlice)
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
