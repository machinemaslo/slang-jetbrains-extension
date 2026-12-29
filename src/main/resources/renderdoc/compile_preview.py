"""Isolated Slang compiler. Retain the session, never reuse a translation unit across edits."""
import ctypes as c
import json
import os
from pathlib import Path
import time


def serve():
    root = Path(os.environ["SLANG_RENDERDOC_WORK"])
    lib = c.CDLL(os.environ["SLANG_PREVIEW_LIBRARY"])
    pointer = c.c_void_p
    string = c.c_char_p
    integer = c.c_int
    signatures = {
        "spCreateSession": (pointer, [string]),
        "spDestroySession": (None, [pointer]),
        "spCreateCompileRequest": (pointer, [pointer]),
        "spDestroyCompileRequest": (None, [pointer]),
        "spProcessCommandLineArguments": (integer, [pointer, c.POINTER(string), integer]),
        "spCompile": (integer, [pointer]),
        "spGetDiagnosticOutput": (string, [pointer]),
        "spGetTargetCodeBlob": (integer, [pointer, integer, c.POINTER(pointer)]),
    }
    for name, (result, arguments) in signatures.items():
        function = getattr(lib, name)
        function.restype = result
        function.argtypes = arguments

    def compile_shader(request, args):
        argv = (string * len(args))(*(arg.encode() for arg in args))
        if lib.spProcessCommandLineArguments(request, argv, len(args)) < 0 or lib.spCompile(request) < 0:
            return (lib.spGetDiagnosticOutput(request) or b"")[:2048]
        blob = pointer()
        if lib.spGetTargetCodeBlob(request, 0, c.byref(blob)) < 0 or not blob:
            raise RuntimeError("spGetTargetCodeBlob")
        # ISlangUnknown::release, ISlangBlob::getBufferPointer and getBufferSize (64-bit ABI).
        methods = c.cast(blob, c.POINTER(c.POINTER(pointer)))[0]
        try:
            size = c.CFUNCTYPE(c.c_size_t, pointer)(methods[4])(blob)
            data = c.CFUNCTYPE(pointer, pointer)(methods[3])(blob)
            if not data or not 20 <= size <= 4194304:
                raise ValueError("SPIR-V size")
            return c.string_at(data, size)
        finally:
            c.CFUNCTYPE(c.c_uint, pointer)(methods[2])(blob)

    session = lib.spCreateSession(None)
    if not session or c.sizeof(pointer) != 8:
        return
    try:
        for number in range(1, 257):
            message = root / f"{number}.json"
            deadline = time.monotonic() + 60
            while not message.exists():
                if time.monotonic() > deadline or not root.exists():
                    return
                time.sleep(0.01)
            args = json.loads(message.read_text(encoding="utf-8"))
            request = lib.spCreateCompileRequest(session)
            if not request:
                return
            try:
                result = compile_shader(request, args)
            finally:
                lib.spDestroyCompileRequest(request)
            pending = root / "result.tmp"
            pending.write_bytes(result)
            pending.replace(root / f"{number}.result")
    finally:
        lib.spDestroySession(session)


try:
    serve()
finally:
    raise SystemExit
