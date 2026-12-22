"""Conservative UAV classification from RenderDoc's DXC DXIL disassembly."""

import re


_binding = re.compile(r"ResBind \{ i32 (\d+), i32 (\d+), i32 (\d+), i8 1 \}")
_legacy = re.compile(r"@dx\.op\.createHandle\(i32 57, i8 1, i32 (\d+),")
_range = re.compile(r"^;.*\sU(\d+)\s+u(\d+)(?:,space(\d+))?\s+1\s*$")
_handle = re.compile(r"%dx\.types\.Handle (%[\w.]+)")
_call = re.compile(r"@dx\.op\.(\w+)")


def directions(text):
    if len(text) > 2 * 1024 * 1024 or text.count("define ") != 1:
        return {}
    ranges = {}
    handles = {}
    modes = {}
    for line in text.splitlines():
        if line.startswith(";"):
            match = _range.match(line)
            if match:
                index, slot, space = match.groups()
                ranges[index] = (int(space or 0), int(slot))
            continue
        line = line.partition(";")[0].strip()
        if "%dx.types.Handle" not in line or line.startswith(("declare ", "%dx.types.Handle = type ")):
            continue
        op = _call.search(line)
        if not op:
            return {}
        name = op.group(1)
        result = line.partition(" = ")[0]
        if name == "createHandleFromBinding":
            binding = _binding.search(line)
            if binding:
                first, last, space = map(int, binding.groups())
                if first != last:
                    return {}
                handles[result] = space, first
            elif "i8 1 }" in line:
                return {}
        elif name == "createHandle":
            binding = _legacy.search(line)
            if binding:
                if binding[1] not in ranges:
                    return {}
                handles[result] = ranges[binding[1]]
        elif name == "createHandleFromHeap":
            return {}
        else:
            args = _handle.findall(line)
            if len(args) != 1:
                return {}
            key = handles.get(args[0])
            if key is None:
                continue
            if name == "annotateHandle":
                handles[result] = key
            elif name in ("bufferLoad", "rawBufferLoad", "textureLoad"):
                modes.setdefault(key, set()).add("READ")
            elif name in ("bufferStore", "rawBufferStore", "textureStore"):
                modes.setdefault(key, set()).add("WRITE")
            else:
                modes.setdefault(key, set()).add("MODIFY")
    return {key: next(iter(values)) for key, values in modes.items() if len(values) == 1}
