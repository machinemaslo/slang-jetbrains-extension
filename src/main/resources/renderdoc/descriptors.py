"""Descriptor layouts, active bindings and constant values shared by graph and pipeline inspection."""

import renderdoc as rd
from bindings import REGISTERS, register_name


def vk_layout(c, compute, add, slot_info=None, resources=None, issues=None, capacity=512):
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
            if issues is not None and array.NumChildren() > limit:
                issues.add("limited")
            for i in range(min(limit, array.NumChildren())):
                yield array.GetChild(i)

    def flags(item):
        return item.FindChild("stageFlags").AsString().replace("VK_SHADER_STAGE_", "").replace("_BIT", "")

    seen = set()
    remaining = capacity
    for layout in dict.fromkeys(map(str, layouts)):
        if layout == str(rd.ResourceId.Null()):
            continue
        info = creation(layout, "vkCreatePipelineLayout")
        if not info and issues is not None:
            issues.add("unavailable")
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
            if not desc and issues is not None and key[1] != str(rd.ResourceId.Null()):
                issues.add("unavailable")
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


def constant_values(c, pipe, shader, stage, index, block, descriptor, label, add, capacity=128):
    if not 0 < block.byteSize <= 65536:
        return "unsupported"
    if block.bufferBacked and not descriptor.flags & rd.DescriptorFlags.InlineData and (
            descriptor.resource == rd.ResourceId.Null() or descriptor.byteSize < block.byteSize):
        return "unavailable"
    pipeline_id = pipe.GetComputePipelineObject() if stage == rd.ShaderStage.Compute else pipe.GetGraphicsPipelineObject()
    values = c.GetCBufferVariableContents(pipeline_id, shader.resourceId, stage, shader.entryPoint, index,
                                         descriptor.resource, descriptor.byteOffset, block.byteSize)
    types = {"Float": "f32v", "Double": "f64v", "SInt": "s32v", "UInt": "u32v", "Bool": "u32v",
             "SShort": "s16v", "UShort": "u16v", "SLong": "s64v", "ULong": "u64v",
             "SByte": "s8v", "UByte": "u8v"}
    remaining = capacity
    issue = "unavailable" if not values and block.variables else ""

    def visit(items, prefix, depth):
        nonlocal remaining, issue
        for item in items:
            if remaining <= 0 or depth > 6:
                issue = "limited"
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
            else:
                issue = "unsupported"

    visit(values, label, 0)
    return issue
