"""Run only during trusted collection, in a time-limited subprocess."""

from pathlib import Path
import sys


def main():
    try:
        import wgpu

        print("wgpu", wgpu.__version__)
        adapter = wgpu.gpu.request_adapter_sync()
        if adapter is None:
            raise RuntimeError("no WebGPU adapter")
        print(dict(adapter.info))
        device = adapter.request_device_sync()
    except (ImportError, OSError, RuntimeError) as error:
        print(f"WebGPU unavailable: {error}")
        return 77

    shader = device.create_shader_module(code=Path("sequence.wgsl").read_text(encoding="utf-8"))
    pipeline = device.create_compute_pipeline(
        layout="auto", compute={"module": shader, "entry_point": "main"})
    try:
        device.create_shader_module(code=Path("invalid.wgsl").read_text(encoding="utf-8"))
    except wgpu.GPUValidationError as error:
        print(error)
    else:
        sys.exit("wgpu accepted invalid.wgsl")
    print("WGSL validation passed", flush=True)

    buffer = device.create_buffer(size=16, usage=wgpu.BufferUsage.STORAGE | wgpu.BufferUsage.COPY_SRC)
    group = device.create_bind_group(
        layout=pipeline.get_bind_group_layout(0),
        entries=[{"binding": 0, "resource": {"buffer": buffer}}])
    encoder = device.create_command_encoder()
    compute = encoder.begin_compute_pass()
    compute.set_pipeline(pipeline)
    compute.set_bind_group(0, group)
    compute.dispatch_workgroups(1)
    compute.end()
    device.queue.submit([encoder.finish()])
    Path("readback.bin").write_bytes(device.queue.read_buffer(buffer))
    return 0


if __name__ == "__main__":
    sys.exit(main())
