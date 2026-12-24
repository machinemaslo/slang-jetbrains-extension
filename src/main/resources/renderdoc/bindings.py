"""Replay-local binding addresses. Root indices are not register spaces."""

import renderdoc as rd


REGISTERS = {"ConstantBlock": "b", "ReadOnlyResource": "t", "ReadWriteResource": "u", "Sampler": "s"}
KINDS = {"b": "CBV", "t": "SRV", "u": "UAV", "s": "Sampler"}


def register_name(prefix, register, space):
    return f"{prefix}{register}, space{space}"


def root_layout(state, add):
    signature = state.rootSignature
    add("RootSignature", signature.resourceId)
    for heap in state.descriptorHeaps:
        add("DescriptorHeap", heap)
    ranges = []

    def record(group, category, visibility, prefix, space, first, count, status):
        if prefix and count > 0:
            ranges.append(dict(group=group, category=category, visibility=int(visibility), prefix=prefix,
                               space=space, first=first, count=count, status=status))

    for i, param in enumerate(signature.parameters[:64]):
        label = f"Root[{i}]"
        visibility = param.visibility
        if param.tableRanges:
            bound = param.heap != rd.ResourceId.Null()
            add(label, "DescriptorTable", param.heap, f"+{param.heapByteOffset}", visibility.name)
            for item in param.tableRanges[:max(0, 512 - len(ranges))]:
                prefix = REGISTERS.get(item.category.name)
                if not prefix:
                    continue
                address = register_name(prefix, item.baseRegister, item.space)
                count = "∞" if item.count == 0xffffffff else item.count
                add(label, KINDS[prefix], address, f"[{count}]", f"+{item.tableByteOffset}")
                record(i, "table", visibility, prefix, item.space, item.baseRegister, item.count,
                       "tableBound" if bound else "declared")
        elif param.constants:
            add(label, "RootConstants", register_name("b", param.reg, param.space),
                f"{len(param.constants)} B", visibility.name)
            record(i, "rootConstants", visibility, "b", param.space, param.reg, 1, "declared")
        else:
            d = param.descriptor
            prefix = REGISTERS.get(rd.CategoryForDescriptorType(d.type).name)
            if prefix:
                add(label, KINDS[prefix], register_name(prefix, param.reg, param.space), visibility.name)
                record(i, "rootDescriptor", visibility, prefix, param.space, param.reg, 1,
                       "boundDescriptor" if d.resource != rd.ResourceId.Null() else "declared")
    for sampler in signature.staticSamplers[:512]:
        add("StaticSampler", register_name("s", sampler.reg, sampler.space), sampler.visibility.name,
            sampler.descriptor.filter.minify.name, sampler.descriptor.addressU.name)
        record(64, "staticSamplers", sampler.visibility, "s", sampler.space, sampler.reg, 1, "boundDescriptor")
    return ranges


def root_match(ranges, stage, prefix, space, register, element=0):
    mask = int(rd.MaskForStage(stage))
    matches = [r for r in ranges if r["prefix"] == prefix and r["space"] == space and
               r["visibility"] & mask and r["first"] <= register and
               register + element < r["first"] + r["count"]]
    return matches[0] if len(matches) == 1 else None


def constant_source(pipe, block, descriptor, layout, stage):
    if block.compileConstants:
        return "Specialization"
    inline = descriptor.flags & rd.DescriptorFlags.InlineData
    if pipe.IsCaptureVK():
        if not block.bufferBacked and block.inlineDataBytes:
            return "PushConstants"
        if inline and any(s["space"] == block.fixedBindSetOrSpace and s["slot"] == block.fixedBindNumber
                          and s["kind"].startswith("INLINE_UNIFORM_BLOCK") for s in layout):
            return "InlineUniform"
    elif pipe.IsCaptureD3D12() and inline:
        root = root_match(layout, stage, "b", block.fixedBindSetOrSpace, block.fixedBindNumber)
        if root and root["category"] == "rootConstants":
            return "RootConstants"
    return "Inline" if inline or not block.bufferBacked else ""


class RootPorts:
    """Keep ranges compact, splitting out only registers with observed accesses."""

    def __init__(self, ranges):
        self.ranges = ranges
        self.observed = {}
        self.used = set()

    def attach(self, target, stage, prefix, space, register, element=0):
        target.update(groupIndex=-2, address=register_name(prefix, register, space))
        root = root_match(self.ranges, stage, prefix, space, register, element)
        if not root:
            return
        address = register_name(prefix, register, space)
        key = root["group"], address
        if key not in self.observed:
            if len(self.observed) >= 512:
                return
            self.observed[key] = dict(space=root["group"], slot=len(self.observed), category=root["category"],
                                      address=address, kind=KINDS[prefix], status="accessed", count=1)
        self.used.add(id(root))
        target.update(groupIndex=root["group"], portIndex=self.observed[key]["slot"], address=address)

    def slots(self):
        slots = list(self.observed.values())
        for root in self.ranges:
            # The full range, including unobserved elements, stays in Pipeline.
            if id(root) in self.used:
                continue
            count = root["count"]
            address = register_name(root["prefix"], root["first"], root["space"])
            slots.append(dict(space=root["group"], slot=len(slots), category=root["category"], address=address,
                              kind=KINDS[root["prefix"]], count=count if count <= 0x7fffffff else -1,
                              status=root["status"]))
        return slots


def direct_heap(pipe):
    """SM 6.6 direct heap indexing has no register, table or reflection index."""
    for use in pipe.GetAllUsedDescriptors(True):
        a = use.access
        if a.staticallyUnused or a.index != rd.DescriptorAccess.NoShaderBinding:
            continue
        prefix = REGISTERS.get(rd.CategoryForDescriptorType(a.type).name)
        if prefix:
            yield use, prefix, f"{a.descriptorStore}[{a.byteOffset}]"
