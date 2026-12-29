"""Shader identity, signatures, buffer layouts and storage access evidence."""

import hashlib
import struct

import renderdoc as rd


def digest(data):
    return hashlib.sha256(data).hexdigest()


def signature(params):
    return [dict(name=p.varName, semantic=p.semanticName, index=p.semanticIndex, slot=p.regIndex,
                 system=p.systemValue.name, components=p.compCount, type=p.varType.name) for p in params]


def fields(members, prefix="", offset=0, depth=0, path=()):
    if depth > 5:
        raise ValueError()
    for ordinal, member in enumerate(members):
        t = member.type
        if member.bitFieldSize or not 1 <= t.elements <= 64 or t.elements > 1 and t.arrayByteStride <= 0:
            raise ValueError()
        name = prefix + member.name
        base = offset + member.byteOffset
        if t.members:
            for index in range(t.elements):
                label = name if t.elements == 1 else f"{name}[{index}]"
                child = path + ((ordinal,) if t.elements == 1 else (ordinal, index))
                yield from fields(t.members, label + ".", base + index * t.arrayByteStride, depth + 1, child)
        else:
            yield dict(name=name, memberPath=path + (ordinal,), offset=base, scalar=t.baseType.name, rows=t.rows, columns=t.columns,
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


def storage_directions(raw, paths=None):
    """Direct SPIR-V storage pointers only. Anything escaping the chain stays RW."""
    if len(raw) < 20 or len(raw) > 1024 * 1024 or len(raw) % 4:
        return {}
    words = struct.unpack("<%dI" % (len(raw) // 4), raw)
    if words[0] != 0x07230203:
        return {}
    slots, spaces, roots, modes = {}, {}, {}, {}
    image_types, image_pointers, images = set(), set(), set()
    pointers, constants, touches = {}, {}, {}
    straight = True
    single_thread = False
    labels = 0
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
        elif op == 16 and len(args) == 5 and args[1] == 17:  # LocalSize
            single_thread = args[2:] == (1, 1, 1)
        elif op == 43 and len(args) == 3:  # OpConstant
            constants[args[1]] = args[2]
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
            pointers[args[1]] = ()
            touches[args[1]] = set()
        elif op == 54:  # OpFunction
            functions += 1
        elif functions:
            if op == 248:
                labels += 1
            if op in (57, 249, 250, 251, 252, 255, 4416, 5380):
                straight = False
            if op == 95:  # OpImageFetch: its literal operand mask is not a pointer ID.
                continue
            if op == 245:  # OpPhi can reference pointers defined later.
                return {}
            if op in (65, 66) and len(args) >= 3 and args[2] in roots:
                roots[args[1]] = roots[args[2]]
                if args[2] in pointers:
                    path = pointers[args[2]]
                    if len(path) + len(args) - 3 > 16:
                        straight = False
                    elif straight:
                        pointers[args[1]] = path + tuple(constants.get(i, -1) for i in args[3:])
            elif op == 83 and len(args) == 3 and args[2] in roots:  # OpCopyObject
                roots[args[1]] = roots[args[2]]
                if args[2] in pointers:
                    pointers[args[1]] = pointers[args[2]]
            elif op == 61 and len(args) >= 3 and args[2] in roots:
                root = roots[args[2]]
                if root in images:  # Loading the image handle is not a texel read.
                    roots[args[1]] = root
                else:
                    modes[root].add("READ")
                    if straight:
                        touches[root].add(pointers.get(args[2], ()))
            elif op == 98 and len(args) >= 4 and roots.get(args[2]) in images:
                modes[roots[args[2]]].add("READ")
            elif op == 99 and len(args) >= 3 and roots.get(args[0]) in images:
                modes[roots[args[0]]].add("WRITE")
            elif op == 62 and len(args) >= 2 and args[0] in roots and args[1] not in roots:
                root = roots[args[0]]
                modes[root].add("WRITE")
                if straight and root in touches:
                    touches[root].add(pointers.get(args[0], ()))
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
        if paths is not None:
            paths.pop(key, None)
        if paths is not None and straight and labels == 1 and root in touches and (
                result[key] == "READ" or (result[key] == "WRITE" and single_thread)):
            paths[key] = touches[root]
    return result


def record_ranges(layout, paths):
    """Resolve constant member indices in declaration order. Exclude all layout padding."""
    stride = layout.get("stride", 0)
    fields = layout.get("fields", [])
    if not stride or not fields or not paths or len(paths) > 128:
        return []
    ranges = set()
    for path in paths:
        if len(path) < 2 or path[0] != 0 or not 0 <= path[1] < 2**31 or min(path) < 0:
            return []
        indices = path[2:]
        found = False
        for field in fields:
            member = field["memberPath"]
            common = min(len(indices), len(member))
            if member[:common] != indices[:common]:
                continue
            found = True
            if (field["scalar"] not in ("Float", "SInt", "UInt") or field["rows"] != 1
                    or not 1 <= field["columns"] <= 4):
                return []
            tail = indices[len(member):]
            elements = range(field["elements"])
            if field["elements"] > 1 and tail:
                if tail[0] not in elements:
                    return []
                elements = (tail[0],)
                tail = tail[1:]
            size = field["columns"] * 4
            offset = field["offset"]
            if tail:
                if len(tail) != 1 or not 1 < field["columns"] or tail[0] >= field["columns"]:
                    return []
                offset += tail[0] * 4
                size = 4
            for index in elements:
                start = offset + index * field["arrayStride"]
                if not 0 <= start <= stride - size:
                    return []
                ranges.add((path[1] * stride + start, size))
                if len(ranges) > 128:
                    return []
        if not found:
            return []
    return [dict(offset=start, size=size) for start, size in sorted(ranges)]


def shader_identity(shader, controller=None):
    debug = shader.debugInfo
    sources = []
    for source in debug.files:
        contents = source.contents.lstrip("\ufeff").replace("\r\n", "\n")
        sources.append(dict(path=source.filename, digest=digest(contents.encode()) if contents else ""))
    bindings = []
    paths = {}
    directions = storage_directions(shader.rawBytes, paths) if shader.readWriteResources else {}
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
                if item.isTexture:
                    # Preserve the shader's sampled type, independent of the bound image format.
                    element = item.variableType
                    layout.update(resourceType=item.textureType.name, scalar=element.baseType.name,
                                  columns=element.columns)
                elif item.variableType.name in ("StructuredBuffer", "RWStructuredBuffer",
                                                "ByteAddressBuffer", "RWByteAddressBuffer"):
                    layout["resourceType"] = item.variableType.name
            if kind == "storage" and item.bindArraySize == 1:
                key = item.fixedBindSetOrSpace, item.fixedBindNumber
                layout["direction"] = directions.get(key, "MODIFY")
                if layout.get("resourceType") in ("StructuredBuffer", "RWStructuredBuffer"):
                    ranges = record_ranges(layout, paths.get(key))
                    if ranges:
                        layout["ranges"] = ranges
            for field in layout.get("fields", ()):
                del field["memberPath"]
            bindings.append(dict(kind=kind, name=item.name, space=item.fixedBindSetOrSpace,
                                 slot=item.fixedBindNumber, count=item.bindArraySize, **layout))
    location = debug.entryLocation
    return dict(binary=digest(shader.rawBytes) if shader.rawBytes else "", encoding=shader.encoding.name,
                stage=shader.stage.name, entry=shader.entryPoint, sourceEntry=debug.entrySourceName,
                **({"debuggable": bool(debug.debuggable)} if hasattr(debug, "debuggable") else {}),
                debugStatus=getattr(debug, "debugStatus", "")[:512],
                **({"threads": dict(zip("xyz", shader.dispatchThreadsDimension))}
                   if shader.stage == rd.ShaderStage.Compute and min(shader.dispatchThreadsDimension) > 0 else {}),
                sourceIndex=debug.editBaseFile if debug.editBaseFile >= 0 else location.fileIndex,
                line=location.lineStart, sources=sources, compiler=debug.compiler.name,
                options=[f.name + "=" + f.value for f in debug.compileFlags.flags],
                inputs=signature(shader.inputSignature), outputs=signature(shader.outputSignature),
                bindings=bindings)
