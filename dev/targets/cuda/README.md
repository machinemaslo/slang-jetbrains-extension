# CUDA fill probe (Linux)

Run `dev/targets/run.py --extended` with a trusted `--slangc` and an empty
`--output` directory. Use trusted SDKs on `PATH`: generated CUDA includes
Slang's prelude by absolute path. Never point the probe at downloaded evidence.

After reviewing and accepting [NVIDIA's terms](https://docs.nvidia.com/cuda/eula/),
run `python -m dev.verification provision cuda --reviewed-cuda-license` on
Linux x86-64 with CPython 3.12–3.14. `python -m dev.verification run extended`
uses the managed tools automatically. CUDA 12.9 requires a compatible host
compiler and headers (e.g. Ubuntu 24.04 with GCC 13); `NVCC_CCBIN` selects
an alternate host compiler. The CUDA checks require no driver or GPU.

* `checks.nvrtc` uses `libnvrtc.so.12` directly in an isolated Python process
  to compile `common/fill.cu` and a consumer of `common/fill.cuh` with their
  original preludes. Both must accept 32-byte global parameters and 48-byte
  tiles, then reject a 24-byte tile assertion. See `cuda/nvrtc.log`, `cu.ptx`
  and `cuh.ptx`. This bypasses Slang's PTX generation but uses the same NVIDIA
  compiler library.
* `checks.cuda` uses NVIDIA's NVCC 12.9.86 with CCCL 12.9.27 and the wheel's
  runtime headers. It compiles `common/fill.cu` to `cuda/nvcc.ptx` for
  compute capability 7.5 and must reject an appended `#error SLANG_INVALID_CUDA`.
* `ptxas` assembles `common/fill.ptx` and must reject an unknown instruction.
  Without Slang PTX (for example, missing NVRTC), it can check `cuda/nvcc.ptx`.
  `checks.ptx.input` identifies the actual input. Assembly targets at least
  SM 75 and checks the CUDA ELF header.
* Diagnostic collection records missing tools or inputs separately. Extended
  verification and Linux fixture replay require all three checks to pass,
  including assembly of the original Slang PTX. Each process has a 90-second
  timeout. The probe accepts fixture files up to 4 MiB.

Logs and control files are under `cuda/`. New collections record runtime as
unavailable. Offline replay can still check historical dispatch records.
