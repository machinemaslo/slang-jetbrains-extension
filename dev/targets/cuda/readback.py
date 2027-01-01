"""Linux CUDA Driver API readback. Only run on trusted, freshly generated PTX."""

import ctypes as c
import base64
import hashlib
import json
from pathlib import Path
import struct
import sys


def readback(driver, ptx, guarded=False):
    def call(name, *args):
        code = getattr(driver, name)(*args)
        if code:
            raise RuntimeError(f"{name}: CUDA error {code}")

    device = c.c_int()
    call("cuDeviceGet", c.byref(device), 0)
    context = c.c_void_p()
    call("cuDevicePrimaryCtxRetain", c.byref(context), device)
    # This entire helper runs in a short-lived subprocess. Releasing its sole
    # primary context reference frees the module and device allocations.
    try:
        call("cuCtxSetCurrent", context)
        module = c.c_void_p()
        call("cuModuleLoadData", c.byref(module), ptx)
        function = c.c_void_p()
        call("cuModuleGetFunction", c.byref(function), module, b"main_0")
        params = c.c_uint64()
        size = c.c_size_t()
        call("cuModuleGetGlobal_v2", c.byref(params), c.byref(size), module, b"SLANG_globalParams")
        if size.value != 32:
            raise ValueError(f"Unexpected global parameter size: {size.value}")

        def upload(data):
            address = c.c_uint64()
            length = c.c_size_t(len(data))
            call("cuMemAlloc_v2", c.byref(address), length)
            call("cuMemcpyHtoD_v2", address, data, length)
            return address

        if guarded:
            name = c.create_string_buffer(256)
            major, minor, version = c.c_int(), c.c_int(), c.c_int()
            call("cuDeviceGetName", name, len(name), device)
            call("cuDeviceGetAttribute", c.byref(major), 75, device)
            call("cuDeviceGetAttribute", c.byref(minor), 76, device)
            call("cuDriverGetVersion", c.byref(version))
            cases = []
            for values in ((2, 7, 3, 4, 5, 6), (-1.0002, 8, 9, -3, 2, 0.5), (4, 0, 1, 2, 3, 4)):
                tile = upload(b"\xa5" * 608)
                settings = upload(struct.pack("<2f", *values[:2]))
                material = upload(struct.pack("<4f", *values[2:]))
                params_data = struct.pack("<4Q", tile.value + 256, 2, settings.value, material.value)
                call("cuMemcpyHtoD_v2", params, params_data, size)
                call("cuLaunchKernel", function, 1, 1, 1, 2, 1, 1, 0, None, None, None)
                call("cuCtxSynchronize")
                raw = c.create_string_buffer(608)
                call("cuMemcpyDtoH_v2", raw, tile, c.c_size_t(608))
                cases.append({"inputs": values, "bytes": base64.b64encode(raw.raw).decode()})
            return {"device": name.value.decode(), "driver": version.value, "capability": [major.value, minor.value],
                    "ptx": hashlib.sha256(ptx).hexdigest(), "launch": [1, 1, 1, 2, 1, 1], "cases": cases}

        tile = upload(bytes(48))
        settings = upload(struct.pack("<2f", 2, 7))
        material = upload(struct.pack("<4f", 3, 4, 5, 6))
        globals_data = struct.pack("<4Q", tile.value, 1, settings.value, material.value)
        call("cuMemcpyHtoD_v2", params, globals_data, size)
        call("cuLaunchKernel", function, 1, 1, 1, 1, 1, 1, 0, None, None, None)
        call("cuCtxSynchronize")
        result = c.create_string_buffer(48)
        call("cuMemcpyDtoH_v2", result, tile, c.c_size_t(48))
        values = struct.unpack("<f12x4ff12x", result.raw)
        if values != (2, 3, 4, 5, 6, 7):
            raise ValueError(f"Incorrect tile: {values}")
    finally:
        call("cuDevicePrimaryCtxRelease_v2", device)


def main():
    try:
        driver = c.CDLL("libcuda.so.1")
    except OSError as error:
        print(error)
        return 77
    code = driver.cuInit(0)
    if code in (34, 100):
        print(f"CUDA driver stub or no device (cuInit: {code})")
        return 77
    if code:
        raise RuntimeError(f"cuInit: CUDA error {code}")
    count = c.c_int()
    code = driver.cuDeviceGetCount(c.byref(count))
    if code:
        raise RuntimeError(f"cuDeviceGetCount: CUDA error {code}")
    if not count.value:
        print("No CUDA devices")
        return 77
    guarded = sys.argv[2:] == ["--guarded"]
    result = readback(driver, Path(sys.argv[1]).read_bytes(), guarded)
    print(json.dumps(result) if guarded else "tile: 2 3 4 5 6 7")
    return 0


if __name__ == "__main__":
    sys.exit(main())
