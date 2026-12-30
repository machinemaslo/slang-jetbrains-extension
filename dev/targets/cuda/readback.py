"""Linux CUDA Driver API readback. Only run on trusted, freshly generated PTX."""

import ctypes as c
from pathlib import Path
import struct
import sys


def readback(driver, ptx):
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
    readback(driver, Path(sys.argv[1]).read_bytes())
    print("tile: 2 3 4 5 6 7")
    return 0


if __name__ == "__main__":
    sys.exit(main())
