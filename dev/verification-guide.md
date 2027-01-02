# What shader verification proves

Use [contributor setup](validation.md#contributor-verification) to reproduce a
check. `python3 -m dev.verification list --json` prints the target contracts
from [coverage.py](verification/coverage.py). Each native collector must
account for the complete `ShaderOutput` registry. A registry change without
matching coverage blocks the candidate.

## Compiler and IDE contracts

For Slang 2026.22 the common compute fixture has 29 successful frontend
reflections and four expected rejections. `c` must report E36107; `cuobj`,
`host-cpp` and `torch` must report E52009. The compiler exit code and
diagnostic must agree. IntelliJ tests check aliases, selectable variants,
profiles, file suffixes, missing validators and invalid sources. The Linux
`frontend` suite separately checks valid and invalid source without requesting
reflection on all 33 targets. It measures three successful launches per target
and requires median latency below 1.5 seconds. Shader Builds also checks
`slangvm` kernel framing without executing the generated module.

| Native runner | Native fixtures | Independent checks |
|---|---|---|
| Linux | `spirv`, `spirv-asm`, `glsl` | SPIR-V Tools, glslang, stage pairs and software Vulkan replay |
| Linux | `cpp`, `llvm-shader-ir` | native compilation, host layout and dispatch, LLVM verifier |
| Linux | `wgsl` | Naga CLI in IntelliJ, WebGPU pipeline validation and software readback |
| Linux | `cuda`, `ptx` | NVCC and NVRTC compilation, header/prelude resolution, stride controls and ptxas |
| Windows | `hlsl`, `dxil`, `dxil-asm`, `dxbc`, `dxbc-asm` | SDK compilers, containers, stage pairs and D3D11/12 WARP readback |
| macOS | `metal`, `metallib`, `metallib-asm` | Xcode compilation, library and layout checks, paravirtual Metal readback |

The [CUDA probe](targets/cuda/README.md) runs entirely on a CPU. The IDE
validates generated outputs and reports compiler errors. No kernel launch,
device memory analysis or CUDA-specific artifact layout inspection is claimed.
The software Vulkan job uses a fresh capture pair for navigation, preview,
benchmarks and stability tests. See [workloads and bounds](validation.md#local-production-workload-checks).

## Evidence boundary

The native jobs compile trusted fixtures. The replay job reads their data,
checks the manifests and artifact relationships, and sends extracted stages
to IntelliJ tests. It never runs recorded commands or helpers. Offline
replay of historical bundles establishes internal consistency only. Older
Linux bundles without NVCC proof cannot satisfy the current candidate.

Merge verification requires the current run's reports and artifacts for all
three systems. Platform exclusions must have a passing owner or a dedicated
integration check. Release additionally requires trusted main provenance,
protected replay and approval. See [candidate checks](validation.md#candidate-checks).
