"""Offline checks for the pinned compute fixtures. Only consume spirv-val accepted binaries."""

from dataclasses import dataclass
from math import prod
import struct


@dataclass(frozen=True)
class Write:
    threads: int
    length: int
    offending: tuple[int, ...]
    location: tuple[int, int] | None


def require(condition, message):
    if not condition:
        raise ValueError(message)


def instructions(binary):
    require(20 <= len(binary) <= 256 * 1024 and len(binary) % 4 == 0, "invalid module size")
    words = struct.unpack(f"<{len(binary) // 4}I", binary)
    require(words[:2] == (0x07230203, 0x10500) and words[4] == 0, "expected SPIR-V 1.5")
    offset = 5
    count = 0
    while offset < len(words):
        count += 1
        size = words[offset] >> 16
        require(count <= 4096 and 0 < size <= len(words) - offset, "invalid instruction extent")
        yield words[offset] & 65535, words[offset + 1:offset + size]
        offset += size


def string(words):
    raw = struct.pack(f"<{len(words)}I", *words)
    value, end, padding = raw.partition(b"\0")
    require(end and len(padding) < 4 and not any(padding), "invalid literal string")
    return value.decode("utf-8")


def single(values):
    value, = values
    return value


def inspect_write(binary, filename, source):
    """Prove the guarded store from SSA definitions and branch edges, independently of source text."""
    try:
        return _inspect(binary, filename, source)
    except (IndexError, KeyError, StopIteration) as error:
        raise ValueError("missing SPIR-V operand or definition") from error


def _inspect(binary, filename, source):
    code = list(instructions(binary))

    def operands(opcode):
        return (args for op, args in code if op == opcode)

    entry = single(operands(15))  # OpEntryPoint
    require(entry[0] == 5 and string(entry[2:4]) == "main", "expected compute main")
    mode = single(operands(16))  # OpExecutionMode LocalSize
    require(mode[:2] == (entry[1], 17) and len(mode) == 5, "unresolved group size")
    threads = prod(mode[2:])
    require(0 < threads <= 1024, "group outside analysis budget")
    require(single(operands(54))[1] == entry[1], "unexpected helper function")
    require(not any(op in (48, 49, 50, 51, 52, 331) for op, _ in code), "specialization")
    index = single(a[0] for a in operands(71) if a[1:] == (11, 29))  # LocalInvocationIndex
    uint = single(a[0] for a in operands(21) if a[1:] == (32, 0))
    pointers = {a[0]: a[1:] for a in operands(32)}
    variables = {a[1]: (a[0], a[2]) for a in operands(59)}
    require(index in entry[4:] and pointers[variables[index][0]] == (1, uint), "index type")
    array = single(key for key, (_, storage) in variables.items() if storage == 4)
    storage, array_type = pointers[variables[array][0]]
    require(array in entry[4:] and storage == 4, "workgroup allocation")
    element, size = single(a[1:] for a in operands(28) if a[0] == array_type)
    constants = {a[1]: a[2] for a in operands(43) if len(a) == 3}
    length = constants[size]
    require(element == uint and 0 < length <= 65536, "unsupported array")

    strings = {a[0]: string(a[1:]) for a in operands(7)}
    debug = {a[0] for a in operands(11) if string(a[1:]) == "NonSemantic.Shader.DebugInfo.100"}
    files = {}
    location = None
    body = []
    in_function = False
    for op, args in code:
        if op == 12:  # OpExtInst
            require(args[2] in debug, "unknown instruction set")
            kind = args[3]
            if kind == 35:  # DebugSource
                files[args[1]] = strings[args[4]]
                if len(args) > 5:
                    require(strings[args[5]] == source, "embedded source mismatch")
            elif kind == 103:  # DebugLine
                location = files[args[4]], constants[args[5]], constants[args[7]]
            elif kind in (23, 24, 104):  # Scope changes and DebugNoLine
                location = None
        elif op == 8:  # OpLine
            location = strings[args[0]], args[1], args[2]
        elif op == 317:
            location = None
        elif op == 54:
            in_function = True
        elif in_function:
            if op == 248:
                location = None
            body.append((op, args, location))

    # Accept exactly one structured selection followed by a reconverged
    # barrier. Debug builds can reload the same immutable input repeatedly.
    indices = set()
    flow = []
    for op, args, loc in body:
        if op == 61 and args[2] == index and args[0] == uint:
            indices.add(args[1])
        elif op == 59 and args[2] == 7:
            continue
        elif op == 62 and args[0] in variables and variables[args[0]][1] == 7:
            continue
        else:
            flow.append((op, args, loc))
    require([op for op, _, _ in flow] == [
        248, 176, 247, 250, 248, 65, 128, 62, 249, 248, 224, 65, 199, 65, 61, 62, 253, 56,
    ], "unsupported control or data flow")
    (_, comparison, merge, branch, taken, address, addition, store, jump, join, barrier,
     output, mask, read, load, publish, _, _) = (args for _, args, _ in flow)
    require(branch == (comparison[1], taken[0], join[0]) and merge[0] == join[0] == jump[0],
            "guard does not dominate the store")
    require(comparison[2] in indices and comparison[3] in constants, "unknown guard")
    require(len(address) == 4 and address[2] == array and address[3] in indices
            and store == (address[1], addition[1]) and addition[2] in indices
            and constants[addition[3]] == 1, "unproven write")
    require(tuple(constants[x] for x in barrier) == (2, 2, 264), "unexpected synchronization")
    require(mask[2] in indices and constants[mask[3]] < length and read[2:] == (array, mask[1])
            and load[2] == read[1] and publish == (output[1], load[1]), "unproven masked read")
    require(variables[output[2]][1] == 12 and output[-1] in indices, "unexpected output")
    limit = constants[comparison[3]]
    offending = tuple(i for i in range(threads) if i < limit and i >= length)
    mapped = None
    if flow[5][2] is not None:
        path, line, column = flow[5][2]
        require(path == filename and 1 <= line <= len(source.splitlines()), "wrong source")
        text = source.splitlines()[line - 1]
        require(text.isascii() and text.count("values[i]") == 1
                and text.startswith("values[i] =", column - 1) and column > 0, "ambiguous write location")
        mapped = line, column
    return Write(threads, length, offending, mapped)
