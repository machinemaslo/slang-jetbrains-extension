# CUDA fill probe (Linux)

Run `dev/targets/run.py --extended` with a trusted `--slangc` and an empty
`--output` directory. Use trusted SDKs on `PATH`: generated CUDA includes
Slang's prelude by absolute path. Never point the probe at downloaded evidence.

* `nvcc` compiles `common/fill.cu` to PTX and must reject an appended `#error`.
* `ptxas` assembles `common/fill.ptx` and must reject an unknown instruction.
  Without Slang PTX (for example, missing NVRTC), it can check `cuda/nvcc.ptx`.
  `checks.ptx.input` identifies the actual input. Assembly targets at least
  SM 75 and checks the CUDA ELF header.
* Validation passes if at least one check passes and none fail. Missing tools
  or inputs are recorded separately. Each process has the shared 90-second
  timeout. The probe accepts fixture files up to 4 MiB.

Set `SLANG_CUDA_RUN=1` during collection to JIT validated PTX on CUDA device 0
through `libcuda.so.1`. The isolated helper dispatches one thread and checks
six floats at offsets 0, 16–28, and 32 of a 48-byte tile. It assumes Slang's
`main_0()` and 32-byte `SLANG_globalParams` ABI. A missing driver or device
is unavailable; launch, JIT and readback errors fail the runtime check.
Logs and control files are under `cuda/` in the output directory.
