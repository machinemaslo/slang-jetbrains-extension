# Target evidence

Use Python 3.10+ with a trusted Slang installation and a new or empty output directory.
On Windows the [DirectX probe](windows/README.md) can run the checked-in shader on WARP.
On macOS the [Metal probe](macos/README.md) enables dispatch with `SLANG_METAL_RUN=1`.

```sh
python -B dev/targets/run.py --slangc /path/to/slangc --output build/targets
python -B dev/targets/run.py --verify build/targets
python -B -m unittest discover -s dev/targets
```

The collection command exits successfully when it produces a verifiable bundle.
Individual target failures are evidence and appear in the summary and `manifest.json`.
`probes.common.targets` records one `noCodegen` reflection request per advertised
target for `fill.comp.slang`, compute entry `main`. For targets in `run.OUTPUTS`
it also records a separate `artifact` request and a `validation` result.
`missing` indicates an unavailable tool, `failed` an unsuccessful attempt or
invalid output, and `skipped` an inapplicable check. A generated file establishes
only emission. The common validators check SPIR-V against Vulkan 1.2, compile
GLSL with glslang and HLSL with DXC, check C++ syntax with Clang, and verify
LLVM shader IR with `opt` when a compatible version is available. Native probe results are
under `probes.windows` or `probes.macos`.

Keep the entire directory, including logs and partial outputs. Common command
paths are relative to the recorded `cwd` (`common/` in the bundle). Commands
and diagnostics can include absolute local paths. Review them before sharing.
The schema 1 manifest hashes every other file. `--verify` checks the inventory,
current source bytes, probe copies, common recipes and successful outputs offline.
Use a stable unpacked directory. Hashes detect changes relative to the manifest;
they cannot authenticate the producer. Use `replay.py` for comparisons or extracting
individual fixtures without invoking recorded tools.

`--ci` additionally requires SPIR-V, GLSL, HLSL, Metal and WGSL emission.
Linux requires SPIR-V Tools, glslang and Clang. Windows requires HLSL compilation, both DirectX
containers and disassemblies, the WARP helper build and readback when WARP
is available. macOS requires Metal compilation and linking. An attempted
Metal dispatch failure fails the job. Missing runtime support remains visible
in the manifest. The workflow uploads evidence even after a failed check.

### Extended Linux collection

Use a trusted checkout, Python 3.12 with `wgpu==0.33.0`, Vulkan drivers,
Clang and LLVM `opt`. This command compiles and runs local fixtures:

```sh
python -B dev/targets/run.py --extended --ci --slangc /path/to/slangc --output build/extended-targets
python -B dev/targets/run.py --verify build/extended-targets --ci
```

`probes.common.backendProbes` records validation and runtime separately:

* `cpu`: freshly generated C++ must match the common output, pass ABI
  assertions and compute the six expected floats without touching a guard.
  Wrong stride, empty dispatch and invalid LLVM dominance must be rejected.
* `wgsl`: wgpu must create a compute pipeline, reject a type error and read
  `[7, 10, 13, 16]`. `wgsl/sequence.slang` uses a portable storage buffer.
  The common fill shader uses `immediate_address_space`, unsupported by this
  wgpu version. Check the adapter in `wgsl/wgpu.log` before claiming hardware.
* [CUDA](cuda/README.md): missing tools and devices are recorded locally.
  Hosted Linux CI provisions NVRTC and ptxas and requires Slang-generated PTX
  to assemble. Device dispatch is opt-in.

No extended probes run during offline verification. The ordinary plugin
build and editor do not launch these test programs.

Download and unpack one **Target validation** artifact per directory. Use the
same checkout as the producer. These commands run without SDKs:

```sh
python3 -I dev/targets/replay.py build/old --compare build/new
python3 -I dev/targets/replay.py build/new --fixture common/fill.spv > build/fill.spv
```

Comparison is exact. Compiler paths, temporary directories and log messages
can differ between equivalent builds. Exit status 1 means differences, 2 a
verification error. Only use `run.py --verify` for deeper recipe checks on
a stable local copy. Never launch programs from downloaded bundles.

## Replay the stage pairs in IntelliJ tests

Use a fresh output directory. `--bundles` accepts one unpacked run or a
directory containing an unpacked run for each platform. For downloaded
bundles, check the Actions run and `probes.common.githubSha` first.

```sh
python3 -I dev/targets/kotlin_replay.py --bundles build/bundles --output build/target-replay
SLANG_TARGET_REPLAY="$PWD/build/target-replay" ./gradlew fastTest --tests '*RecordedTargetTest'
```

The bridge hashes each inventory once, checks the stage sources against this
checkout, and extracts only complete vertex/matching/mismatching triples.
Stripped triples are included when all three passed disassembly checks.
For each validated SPIR-V compute fixture, Kotlin checks `tiles` at set 2,
binding 2, stride 48 and offsets 0/16/32.
The Kotlin test uses the production decoder and localized pipeline diagnostics:
location 2 or `TEXCOORD2` must accept float2 and flag a float3 consumer.
CI requires SPIR-V from all three platforms and DXIL and DXBC from Windows.
