"""Compile the fresh common CUDA outputs with NVRTC, without a driver or GPU."""

import ctypes as ct
from pathlib import Path
import sys


def checked(code):
    if code:
        raise RuntimeError(f"NVRTC API error {code}")


def compile_source(lib, source, name, negative):
    if b"\0" in source:
        raise ValueError("embedded NUL in CUDA source")
    program = ct.c_void_p()
    checked(lib.nvrtcCreateProgram(ct.byref(program), source, name.encode(), 0, None, None))
    try:
        options = (ct.c_char_p * 2)(b"--std=c++17", b"--gpu-architecture=compute_75")
        result = lib.nvrtcCompileProgram(program, len(options), options)
        size = ct.c_size_t()
        checked(lib.nvrtcGetProgramLogSize(program, ct.byref(size)))
        log = ct.create_string_buffer(size.value)
        checked(lib.nvrtcGetProgramLog(program, log))
        print(log.value.decode(errors="replace"))
        if negative:
            if result != 6 or b"invalidTileStride" not in log.value:  # NVRTC_ERROR_COMPILATION
                raise ValueError("NVRTC did not reject the invalid stride")
            return
        checked(result)
        checked(lib.nvrtcGetPTXSize(program, ct.byref(size)))
        ptx = ct.create_string_buffer(size.value)
        checked(lib.nvrtcGetPTX(program, ptx))
        return ptx.value
    finally:
        checked(lib.nvrtcDestroyProgram(ct.byref(program)))


def main():
    try:
        lib = ct.CDLL("libnvrtc.so.12")
    except OSError as error:
        print(error)
        return 77
    major, minor = ct.c_int(), ct.c_int()
    checked(lib.nvrtcVersion(ct.byref(major), ct.byref(minor)))
    print("NVRTC", major.value, minor.value)
    for suffix in ("cu", "cuh"):
        path = Path("../common") / f"fill.{suffix}"
        source = path.read_bytes() + b"""
static_assert(sizeof(GlobalParams_0) == 32, "global params");
static_assert(sizeof(Tile_0) == 48, "tile stride");
"""
        if suffix == "cuh":
            source += b'extern "C" __global__ void checkHeader() { globalParams_0->tiles_0[0].weight_0 = 1; }\n'
        ptx = compile_source(lib, source, path.name, False)
        if suffix == "cuh" and b".entry checkHeader(" not in ptx:
            raise ValueError("missing header consumer")
        Path(f"{suffix}.ptx").write_bytes(ptx)
        invalid = source + b'static_assert(sizeof(Tile_0) == 24, "invalidTileStride");\n'
        compile_source(lib, invalid, path.name, True)
        print(path.name, "compiled and rejected invalid stride")
    return 0


if __name__ == "__main__":
    sys.exit(main())
