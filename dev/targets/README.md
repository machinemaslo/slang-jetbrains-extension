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

## Wave 10: capability matrix, SDK and upstream reflection

Run from the repository root. The matrix accepts three stable, unpacked CI bundles
from one commit. It verifies the recipes offline and prints Markdown. Check the
run identity separately. Recipe 2 adds nine output attempts to the original 15;
older bundles retain their original commands and untested cells.

```sh
python3 -B -m dev.targets.matrix build/bundles
python3 -B -m dev.targets.sdk_probe --count 100 --require-dxc
git clone --depth 1 --branch v2026.22 https://github.com/shader-slang/slang.git build/slang
python3 -B -m dev.targets.upstream build/slang
```

On Linux, `SLANGC` or `--slangc` selects the installed compiler. The SDK probe
expects the vcpkg layout, clang++, SPIR-V Tools and `/proc`. Omit `--require-dxc`
to allow a run without DXC; `dxc: null` means HLSL had no independent layout check.
The probe builds a temporary executable, compiles the fixed shader and two edits,
and never executes shader outputs. Four separate processes cover each target
alone and both pair orders. Each retains one global session and recreates the
compilation session on every iteration. Timings and Linux RSS samples are JSON.

For the optional native comparison, use a trusted, clean checkout and build the
matching upstream runner separately. A minimal Linux configuration used locally:

```sh
git -C build/slang submodule update --init --depth 1 --jobs 4 \
  external/{miniz,lz4,unordered_dense,lua,fast_float,nlohmann-json,catch2,cmark,spirv-headers,vulkan,slang-rhi,glm,replxx,tinyobjloader,imgui}
cmake -S build/slang -B build/slang-native -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_C_COMPILER=clang -DCMAKE_CXX_COMPILER=clang++ -DCMAKE_CXX_FLAGS_RELEASE='-O1 -DNDEBUG' \
  -DSLANG_ENABLE_TESTS=ON -DSLANG_ENABLE_GFX=OFF -DSLANG_ENABLE_EXAMPLES=OFF \
  -DSLANG_ENABLE_DXIL=OFF -DSLANG_RHI_ENABLE_CUDA=OFF -DSLANG_RHI_ENABLE_OPTIX=OFF \
  -DSLANG_RHI_ENABLE_VULKAN=OFF -DSLANG_ENABLE_MIMALLOC=OFF -DSLANG_ENABLE_SLANG_GLSLANG=OFF \
  -DSLANG_ENABLE_CUDA=OFF -DSLANG_ENABLE_OPTIX=OFF -DSLANG_SLANG_LLVM_FLAVOR=DISABLE \
  -DSLANG_ENABLE_SLANGI=OFF -DSLANG_ENABLE_AFTERMATH=OFF -DSLANG_ENABLE_XLIB=OFF
cmake --build build/slang-native --target slang-test -j 4
python3 -B -m dev.targets.upstream build/slang --slang-test build/slang-native/Release/bin/slang-test
```

The installed CLI reads 19 recipes and expected JSON from the pinned Git objects.
Warnings are recorded separately. The optional runner must pass the same 19 named
reflection tests. `-api none -skip-api-detection` excludes GPU execution; the
extra `COMPARE_HLSL` directive in `parameter-block-explicit-space` was ignored
in the local build. CI runs the installed CLI comparison and SDK probe only.
