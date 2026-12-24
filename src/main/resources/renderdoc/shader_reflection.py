"""Shader identity, signatures, buffer layouts and storage access evidence."""

import hashlib
import struct

import renderdoc as rd


def digest(data):
    return hashlib.sha256(data).hexdigest()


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
                if item.isTexture:
                    # Preserve the shader's sampled type, independent of the bound image format.
                    element = item.variableType
                    layout.update(resourceType=item.textureType.name, scalar=element.baseType.name,
                                  columns=element.columns)
                elif item.variableType.name in ("StructuredBuffer", "RWStructuredBuffer",
                                                "ByteAddressBuffer", "RWByteAddressBuffer"):
                    layout["resourceType"] = item.variableType.name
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
