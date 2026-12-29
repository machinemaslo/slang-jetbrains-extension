"""One replacement per replay request. Never expose a modified controller to other clients."""

import base64
from contextlib import contextmanager
import hashlib
import struct

import renderdoc as rd
from rd_replay import Failure


def interface(blob):
    """Compare a single-entry SPIR-V pipeline interface independently of result IDs."""
    if not 20 <= len(blob) <= 4 * 1024 * 1024 or len(blob) % 4:
        raise Failure("UNSUPPORTED", "SPIR-V size")
    words = struct.unpack("<%dI" % (len(blob) // 4), blob)
    if words[0] != 0x07230203:
        raise Failure("UNSUPPORTED", "SPIR-V header")
    types, decorations, variables = {}, {}, []
    entries, modes, capabilities = [], [], []
    index = 5
    while index < len(words):
        size, op = words[index] >> 16, words[index] & 65535
        if not size or index + size > len(words):
            raise Failure("UNSUPPORTED", "SPIR-V instruction")
        args = words[index + 1:index + size]
        index += size
        if op == 15:  # OpEntryPoint: execution model and name
            name = struct.pack("<%dI" % (len(args) - 2), *args[2:]).split(b"\0", 1)[0]
            entries.append((args[0], name))
        elif op == 16:
            modes.append(args[1:])
        elif op == 17:
            capabilities.append(args)
        elif op in (71, 72):
            decorations.setdefault(args[0], []).append((op, args[1:]))
        elif op in (73, 74, 75, 331, 332) or 48 <= op <= 52:
            raise Failure("UNSUPPORTED", "specialized SPIR-V interface")
        elif 19 <= op <= 32:
            types[args[0]] = (op, args[1:])
        elif op == 43:
            types[args[1]] = (op, (args[0], *args[2:]))
        elif op == 59 and args[2] in (0, 1, 2, 3, 9, 12):
            variables.append(args)
    if len(entries) != 1:
        raise Failure("UNSUPPORTED", "multiple entry points")

    def attributes(key):
        return tuple(sorted(decorations.get(key, [])))

    signatures = {}

    def signature(key, depth=0):
        if key in signatures:
            return signatures[key]
        if depth > 32 or key not in types:
            raise Failure("UNSUPPORTED", "SPIR-V type")
        op, args = types[key]
        if op in (23, 24, 25, 27, 29, 43):
            args = (signature(args[0], depth + 1), *args[1:])
        elif op in (28, 30):
            args = tuple(signature(arg, depth + 1) for arg in args)
        elif op == 32:
            args = (args[0], signature(args[1], depth + 1))
        signatures[key] = hashlib.sha256(repr((op, args, attributes(key))).encode()).digest()
        return signatures[key]

    layout = sorted((storage, attributes(key), signature(kind)) for kind, key, storage, *_ in variables)
    return entries, sorted(modes), sorted(capabilities), layout


@contextmanager
def temporary_shader(controller, replacement):
    if not replacement:
        yield
        return
    stage = {"Pixel": rd.ShaderStage.Pixel, "Compute": rd.ShaderStage.Compute}.get(replacement["stage"])
    if stage is None:
        raise Failure("UNSUPPORTED", "shader stage")
    controller.SetFrameEvent(replacement["event"], True)
    pipe = controller.GetPipelineState()
    original = pipe.GetShader(stage)
    shader = pipe.GetShaderReflection(stage)
    if not shader or hashlib.sha256(shader.rawBytes).hexdigest() != replacement["binary"]:
        raise Failure("CHANGED", "shader binary")
    code = replacement.get("code") or base64.b64decode(replacement["spirv"], validate=True)
    if interface(shader.rawBytes) != interface(code):
        raise Failure("UNSUPPORTED", "pipeline interface changed")
    target, errors = controller.BuildTargetShader(shader.entryPoint, rd.ShaderEncoding.SPIRV, code,
                                                   rd.ShaderCompileFlags(), stage)
    if target == rd.ResourceId.Null():
        raise Failure("REPLAY", errors[:512])
    try:
        controller.ReplaceResource(original, target)
        try:
            yield
        finally:
            controller.RemoveReplacement(original)
    finally:
        controller.FreeTargetResource(target)
