# Phase 3 — Performance and safety analysis across all Slang targets

Verification report · 2 January 2027 · Slang 2026.22

## Decision

Run the Linux checks through the existing [verification tools](verification-guide.md):

```sh
python3 -B -m dev.verification run safety validation-benchmark
python3 -B -m dev.verification report
```

The default IDE run has one warmup and three measured rounds for smoke
testing. Set `SLANG_VALIDATION_ROUNDS=100` for a baseline. Raw samples and
compiler evidence are under `build/verification`. The safety job requires
the pinned Slang, DXC with DXV, Naga, glslang, SPIR-V Tools, Clang and LLVM.
It never dispatches the test shaders. The benchmark uses the Gradle test
toolchain, IntelliJ and `spirv-val`.

The [paired controls](verification/safety_controls.py) cover nine questions
on every target. Of 33 targets, 32 accepted the arithmetic controls and
reported `E30002` for division by zero, `E41030` for the invalid shift and
`E31102` for zero workgroup size. Leave these diagnostics to Slang. The C
target rejected the resource fixture. Twenty targets accepted both the
uniform and divergent barrier fixtures. The remaining thirteen rejected the
control itself. Successful frontend checks cannot establish synchronization.

The [offline artifact checks](verification/safety.py) cover 119 products
across 11 targets. Only the guarded SPIR-V fixture has a checked proof of
the offending indices and their source attribution. The verifier accepts
one known flow shape and fails closed on unsupported operations. It has no
editor diagnostic path. A second SPIR-V compilation cannot establish defects
in other builds: CUDA uses launch dimensions, WGSL lost source locations, and
the CPU backends rejected the barrier.

## 3.1 Establish the target inventory

The installed `slangc -h target`, [ShaderOutput](../src/main/kotlin/slanglsp/build/targets/ShaderOutput.kt)
and [verification registry](verification/coverage.py) agree on **33 concrete
outputs**. Exclude `unknown`, `none`, aliases and removed enum values. Treat
the pinned compiler as the reference; repeat discovery on upgrades.

| Current capability | Count | Meaning |
|---|---:|---|
| Frontend | 33 | The editor can request `-no-codegen` checks. |
| Generation enabled | 19 | The plugin can request an output given a suitable entry, profile, platform and toolchain. |
| Frontend only | 14 | No production generation path for this selection. Development probes may go further. |
| Native collector output contracts | 16 | Eight Linux, five Windows and three macOS contracts. These are requirements, not results from this run. |

The additional generation targets are `hpp`, `cuh` and `slangvm`. The VM envelope check belongs
to the plugin and specialized probes. The native collector currently groups
it with recognized targets. Preserve that distinction in reporting. Existing
development reflection probes have separate expectations (29 successes and
four fixture rejections); those numbers do not describe frontend support.

### Target-by-target work plan

**G** = generation enabled today; **F** = frontend only today. Every row
inherits the frontend positive and negative tests. The last two columns
describe checks to run or extend, including existing verification work.
They do not grant production safety coverage.

| Target | IDE | Artifact test and owner | Safety question or stopping point |
|---|:---:|---|---|
| `spirv` | G | Linux: validate exact binary with environment-matched SPIR-V Tools | Trace workgroup index, guard, array and store; verify both debug encodings. |
| `spirv-asm` | G | Linux: assemble exact text and validate, including malformed control | Check that source records survive assembly; keep assembly offsets distinct from Slang positions. |
| `glsl` | G | Linux: glslang for the selected stage, validate its SPIR-V | Track numeric file IDs through both translations. Scope findings to this downstream product. |
| `hlsl` | G | Windows: compile generated text with DXC and matching shader model | Trace `#line`, entry, `numthreads` and group index through DXC. |
| `dxil` | G | Windows: DXC inspection, DXIL validator and trusted D3D12 WARP controls | Match debug information to the exact binary; test thread IDs, shared addresses, branches and barriers. |
| `dxil-asm` | G | Windows: check listing structure and negative controls | Determine which operations and locations survive; avoid inferring binary validation from text. |
| `dxbc` | G | Windows: FXC/D3D inspection and trusted D3D11 WARP controls | Inspect SM5 tokens, register flow and available debug chunks independently of DXIL. |
| `dxbc-asm` | G | Windows: disassemble reference binary and compare supported facts | Suppress source findings where register provenance or mapping is lost. |
| `wgsl` | G | Linux: Naga validation, WebGPU pipeline creation and trusted readback | Compare WGSL uniformity and bounds rules; identify a reliable Slang mapping or retain generated-file diagnostics only. |
| `wgsl-spirv` | F | Linux: reproduce compiler failure, retest with a compatible Tint installation | Require evidence for the WGSL-to-SPIR-V path, including robustness transformations. |
| `wgsl-spirv-asm` | F | Linux: resolve Tint, assemble listing, validate product | Verify both translation steps and debug retention before attempting source attribution. |
| `metal` | G | macOS ARM64: compile generated MSL with Xcode | Confirm entry renaming, threadgroup storage, actual group shape and line mappings. |
| `metallib` | G | macOS: load expected functions and run safe Metal controls | Use documented metadata and matching debug data. Keep runtime observations dispatch-specific. |
| `metallib-asm` | G | macOS: check listing against known function and negative fixture | Record available operations; stop where the format or location mapping is unstable. |
| `cuda` | G | Linux: compile generated code with NVCC and NVRTC using actual preludes | Track `threadIdx`, `blockDim`, shared arrays and synchronization. Establish launch constraints. |
| `cuh` | G | Linux: exported declarations with Clang CUDA and full SDK follow-up | Check signatures, address spaces and ABI. A declaration alone has no invocation behavior. |
| `ptx` | G | Linux: assemble for the selected architecture with `ptxas` | Inspect predicates, `%tid`, `%ntid`, `.reqntid`, `.file` and `.loc`; `.maxntid` gives an upper bound. |
| `cuobj` | F | Linux: establish supported input and compiler route, inspect actual cubin with NVIDIA tools | Require architecture and binary identity. A separately compiled PTX file cannot establish cubin behavior. |
| `cpp` | G | Linux: Clang syntax, record layouts and trusted CPU controls | Test local arrays and integer operations under CPU semantics; preserve unsupported-feature diagnostics. |
| `llvm-shader-ir` | G | Linux: `opt -passes=verify`, inspect shader entry and debug metadata | Test actual loads/stores, index widths, optimization and `!DILocation`. Pointer arithmetic alone is insufficient. |
| `c` | F | Linux: establish a supported C fixture and compile it as C | Check available features and ABI. Preserve a pinned rejection if generation fails. |
| `hpp` | G | Linux: include exported declarations in a C++ consumer | Compare signature, alignment, size and offsets with positive and negative static assertions. |
| `torch` | F | Linux: identify required binding exports and pinned PyTorch headers | Check generated binding signatures and tensor contracts only where explicit. |
| `host-cpp` | F | Linux: use a host entry and compile generated source with Clang | Test host locations, local arrays and ABI separately from kernel wrappers. |
| `llvm-host-ir` | F | Linux: generate host IR and run LLVM verifier | Verify host function identity, data layout and debug locations. |
| `object-code` | F | Native host: inspect shader object architecture, symbols and relocations | Check shader entry ABI and any documented debug records. |
| `host-object-code` | F | Native host: inspect host object and link trusted harness | Check host exports and debug references separately from shader objects. |
| `shader-sharedlib` | F | Native host: inspect exports of a shader library | Confirm kernel ABI; loading is restricted to isolated trusted tests. |
| `sharedlib` | F | Native host: inspect host library exports and dependencies | Check host ABI and link diagnostics. |
| `exe` | F | Native host: link a known host program, inspect executable headers | Check architecture and entry; never launch arbitrary project output. |
| `host-callable` | F | Isolated SDK test: reuse trusted callable sequence probe | Verify callable symbol, lifetime and expected data; no file output required. |
| `host-host-callable` | F | Isolated SDK test: establish a host callable fixture and contract | Verify host ABI and lifetime independently from shader callable behavior. |
| `slangvm` | G | Linux: check versioned envelope, lengths, sections and corrupt controls | Stop at structural evidence until a supported semantic interface exists. |

For each F row, record whether a valid entry exists, which tool or API is
required, and the precise failure if unavailable. Promotion to G requires
an actual product, invalid-input and missing-tool tests, bounded cleanup,
dependency tracking and a truthful validation outcome. Some callable targets
may remain SDK-test-only. GPU synchronization is inapplicable to headers and
ordinary host programs. Report applicability separately from missing tools.

## 3.2 Local measurements and experiments

Linux x86-64, Intel Core Ultra X7 358H, Slang 2026.22, SPIR-V Tools 2026.5.
These are local observations. No unsafe shader was dispatched.

### Frontend baseline

The [frontend probe](verification/frontend.py) passed **33/33** targets:
99 successful launches (three per target) and 33 invalid-source checks for
`E30015`. It checks that no output is produced. Per-target median CLI times
ranged from **146.14 to 171.94 ms**; the median of the 33 medians was
**161.13 ms**. This includes process startup. Three samples cannot establish
tail latency. The fixture has no imports, editor, validation tool or publication.

Earlier local plugin tests measured P95 of **0.864 ms** for validation cache
access, **0.153 ms** for dependency search, **4.48 µs** for warm packing and
**107.09 µs** for edited packing. These are separate workloads. The
[SDK pilot](targets/sdk/benchmark.md) reported 4.77 ms median for nine reused
worker SPIR-V samples including development reflection and hashing. It cannot
predict end-to-end IDE performance or establish a speedup for this workload.

### Guarded and invalid workgroup writes

Save this as `bad.slang`; change only `i < 64` to `i < 32` for `guarded.slang`.

```slang
RWStructuredBuffer<uint> outputData;
groupshared uint values[32];
[shader("compute")] [numthreads(64,1,1)]
void main(uint i : SV_GroupIndex) {
    if (i < 64) values[i] = i + 1;
    GroupMemoryBarrierWithGroupSync();
    outputData[i] = values[i & 31];
}
```

For a full 64-invocation group the first guard admits indices 32–63 beyond
the fixed array. The second guard excludes them. The barrier is outside the
branch in both files. The final masked read is in range. The external output
buffer has unknown capacity, so the experiment makes no claim about its bounds.

The direct SPIR-V matrix used both inputs, default optimization and `-O0`
through `-O3`, default debug and `-g0` through `-g3`, and `spirv_1_5`.
**All 50 binaries passed Vulkan 1.2 validation**, including all 25 invalid
write cases. Each retained three `OpAccessChain` instructions, one conditional
branch and one control barrier. Counting instructions cannot distinguish the
two programs. The comparison operand and the path reaching the store matter.

| Debug setting | Binaries | Location records | First workgroup write |
|---|---:|---|---|
| default or `-g0` | 20 | None observed | No artifact line attribution |
| `-g1` | 10 | 5–8 `OpLine` records | Line 5, column 17 |
| `-g2` or `-g3` | 20 | 6–9 `NonSemantic.Shader.DebugInfo.100` `DebugLine` records | Line 5, column 17; source embedded |

The location points to the start of `values`, not a complete expression
range. Require a unique source match before highlighting. On the guarded
`-O0` fixture the binary grew from 1,056 bytes at default debug to 1,288
at `-g1` and 3,248 at `-g2`/`-g3`. Keep user flags unchanged. Debug artifacts
can contain source, absolute paths and options. Exclude them from telemetry
and avoid retaining embedded source in history.

### Other paths tested

| Probe | Observation | Consequence |
|---|---|---|
| HLSL, GLSL, WGSL, CUDA, Metal | All 40 source outputs generated: two inputs × two optimizations (`-O0`, `-O3`) × two debug levels (`-g0`, `-g2`) × five languages. | Generation establishes availability for this fixture. |
| GLSL → glslang → SPIR-V | All eight downstream binaries passed `spirv-val` for Vulkan 1.2. GLSL used numeric file IDs. | Preserve file-ID associations. The invalid write also survived validation as an accepted program. |
| HLSL and DXIL | Eight HLSL outputs compiled with DXC, eight direct DXIL binaries and eight DXIL listings retained the guard and group size. DXV accepted all 16 binaries. | Debug locations can reference generated HLSL. Windows runtime coverage remains separate. |
| WGSL | Naga accepted all eight outputs. The sample retained group size, local index, array, guard and barrier. No original line markers observed. | A generated line cannot be used directly in Slang. |
| CUDA and Metal | Sample entries became `main_0`; CUDA linearized with `blockDim`, Metal used a threadgroup index calculation. | Check actual launch shape, partial groups and entry mapping. |
| Source-map mode | `-line-directive-mode source-map -O0 -g2` produced no visible sidecar or source URL in the five tested source outputs. | No usable CLI map was established by this invocation. |
| C++ and LLVM shader IR | Both rejected the barrier fixture with `E36107`. A separate local-array fixture passed Clang and LLVM verification at `-O0 -g0` and `-O3 -g2`. LLVM showed zero and five `!DILocation` records respectively. | Use CPU-specific fixtures. Vary optimization and debug independently before attributing changes. |
| `wgsl-spirv` | Local-array fixture returned `E99997` (“unhandled code generation target”) in both tested configurations. | Preserve a reproducer and retest upstream. Treat as compiler failure. |
| `wgsl-spirv-asm`, PTX | Missing Tint and NVRTC respectively (`E00100`). | Toolchain gaps; no verdict on native safety. |

Separate trusted runtime controls passed on this machine. WebGPU created
the compute pipeline, rejected the invalid WGSL control and returned all
four expected words on Intel Arc B390 through Mesa Vulkan. The CPU control
matched six floats and preserved its guard. Neither test executed a shader
containing an invalid workgroup write. The safety process reported a maximum
child RSS of 252,300 KiB across its compiler and tool invocations.

The array fixture used for CPU and additional target probes:

```slang
RWStructuredBuffer<uint> outputData;
[shader("compute")] [numthreads(1,1,1)]
void main(uint3 tid: SV_DispatchThreadID) {
    uint values[4] = { 11,12,13,14 };
    uint i = tid.x & 3;
    outputData[tid.x] = values[i];
}
```

### Reproduction

Run from the repository root with the pinned installation, a fresh output
directory and the two workgroup files above in the current directory.
The Python snippet performs compilation and static inspection only.

```sh
export SLANGC="$PWD/vcpkg_installed/x64-linux/tools/shader-slang/slangc"
"$SLANGC" -version
"$SLANGC" -h target
python3 -B -c 'from dev.verification.coverage import check_registry; check_registry()'
python3 -B -m dev.verification.frontend "$SLANGC" build/phase3-frontend
```

```python
from itertools import product
from pathlib import Path
from subprocess import run
import os

out = Path("build/phase3-matrix")
out.mkdir(parents=True, exist_ok=False)
for name, opt, debug in product(("bad", "guarded"), ("", "-O0", "-O1", "-O2", "-O3"),
                                ("", "-g0", "-g1", "-g2", "-g3")):
    binary = out / f"{name}{opt}{debug}.spv"
    run([os.environ["SLANGC"], f"{name}.slang", "-entry", "main", "-stage", "compute",
         "-target", "spirv", "-profile", "spirv_1_5", *filter(None, (opt, debug)),
         "-o", binary], check=True, timeout=15)
    run(["spirv-val", "--target-env", "vulkan1.2", binary], check=True, timeout=15)
    run(["spirv-dis", binary, "-o", binary.with_suffix(".asm")], check=True, timeout=15)
```

Inspect the entry's `LocalSize`, `LocalInvocationIndex`, array length,
`OpULessThan`, branch targets, first workgroup access and its consuming
store. Check the active line record and source file. For source outputs
replace the target and suffix, omit the SPIR-V profile and use the four
flag pairs above. For GLSL run `glslangValidator -V --target-env vulkan1.2
-S comp -o checked.spv input.glsl` before validating the resulting binary.

## 3.3 Editor measurements

The [IDE benchmark](../src/test/kotlin/slanglsp/build/ValidationBenchmarkTest.kt)
measures through diagnostic publication and daemon restart requests. It does
not time screen paint. Each row below has 100 measured rounds on the local
Linux machine, after one warmup. The machine also ran other verification
tasks during portions of the test. These are advisory P95 values in ms.

| Workload | Edit to publication | Hit to publication | Error EDT work | Cancellation join |
|---|---:|---:|---:|---:|
| Tiny | 200.77 | 1.16 | 0.20 | 26.36 |
| Small, 8 dependencies | 179.92 | 1.02 | 0.15 | 25.80 |
| Typical, 48 dependencies | 212.44 | 1.30 | 0.14 | 31.68 |
| Large, 256 dependencies | 203.57 | 1.73 | 0.14 | 30.00 |
| Shared, 32 rotating entries | 195.03 | 0.66 | 0.11 | 26.68 |
| Changing defines | 193.28 | 0.69 | 0.11 | 26.42 |
| Generic function | 213.57 | 0.71 | 0.10 | 29.82 |
| Stress, 512 branches | 298.42 | 0.72 | 0.12 | 27.99 |

In 100 automatic rounds, repair took 419.31 ms on save and 396.73 ms
while typing, including 200 ms debounce. The respective evidence lookups
took 0.127 and 0.067 ms; cached layout hover took 1.095 and 0.673 ms.
These hover samples exclude `slangd` and HTML formatting. The small
workload's compiler interval alone took 169.48 ms. The current CLI misses
the 15 ms warm compilation goal.

Whole-JVM allocations during typical edits were 2,008,208 bytes at P95.
Concurrent IDE allocations contribute to that number. Cancellation timing
ends when the last consumer joins the cancelled job. It does not separately
measure OS process exit. Repeated fresh IDEs, isolated allocation profiles,
broader workload shapes and cross-platform comparisons remain outstanding.

### Measurement boundaries and remaining coverage

Use the existing [compiler](../src/main/kotlin/slanglsp/build/ShaderCompiler.kt),
[execution path](../src/main/kotlin/slanglsp/build/engine/ShaderCompilation.kt),
[artifact checks](../src/main/kotlin/slanglsp/build/engine/ArtifactValidation.kt)
and [validation coordinator](../src/main/kotlin/slanglsp/build/validation/ShaderValidation.kt).
Add test-only timing around existing boundaries. Avoid another production
cache, scheduler or service. Correlate a request, shared compilation and
publication separately so joining a compilation does not double-count CPU.

| Interval | Record |
|---|---|
| Editor event → admission → start | Debounce, queue delay, accepted/joined/rejected, cancellation reason |
| Inputs | Tracked revision lookup, dependency search, disk verification, unsaved snapshots, bytes copied |
| Tools | Cold discovery, warm reuse, replacement, missing compiler or validator |
| Execution | Process startup where observable, wall time, exit status, depfile parsing and cleanup |
| Artifact checks | Each validator or downstream compiler, product size, decoding, unsupported/oversize rejection |
| Cache | Insertion, reuse, eviction, retained bytes, stale evidence removed |
| Publication | Diagnostic calculation, queue to EDT, EDT work, first visible revision, stale results discarded |
| Cancellation | Invalidation to process exit, slot release and last attempted publication; count orphan processes |
| Hover | Evidence lookup alone, source work, HTML and asynchronous `slangd` separately |

Measure elapsed time with a monotonic clock. Report total event-to-visible
and post-debounce latency directly. Overlapping stage percentiles cannot be
added. Keep cache hits, misses, failures and cancellation in separate series.
Report raw sample counts, P50/P95/P99, worst case, tool versions, machine,
power mode, filesystem, JVM, warmup, worker count and instrumentation overhead.
Use at least 100 warm observations per primary case; target 1,000 for P99
decisions. Report sparse cold samples individually. Rotate order, repeat in
three fresh IDE processes and compare instrumented and uninstrumented runs.

Measure JVM allocation with JFR and retained graphs after quiescence.
Measure child peak RSS and CPU separately. Test repeated edits, eviction,
project close, multiple projects and trust revocation. Track the current
48 MiB compiler and 12 MiB history estimates, disk dependency store and
other caches separately. Check that evicted interfaces become collectible
and stale derived diagnostics disappear. Preserve prior validation outcomes.
Never interpret a cache weight as a limit on total IDE memory.

### Workloads

| Fixture | Size and variation | Main measurement |
|---|---|---|
| Tiny | One file, one entry | Startup and minimum frontend cost |
| Small | 5–10 dependencies | Typical warm edit and save |
| Typical | 30–100 dependencies, nested imports | Snapshot, depfile and publication costs |
| Large | 200–500 dependencies, deep and wide graphs | Traversal, memory and cancellation |
| Shared | 32 entries, shared and independent headers | Invalidation fan-out and unaffected jobs |
| Variants | Multiple profiles, defines, layout flags, target switches | Correct reuse and separation |
| Complex | Generics, interfaces, specialization and macros | Evidence loss, mapping and compile cost |
| Stress | Generated control flow and artifacts around current decoder limits | Bounded rejection, cancellation, retention |

Use deterministic generated projects plus pinned, licensed real-world
fixtures. Run tiny frontend controls for all 33 outputs. Run product checks
for each applicable target with a valid fixture on its owner OS. Run the
full workload matrix first on representative products from each family;
expand any family where paths differ. Include unchanged saves, unrelated
dirty documents, imported edits, missing includes, concurrent explicit and
automatic validation, tool replacement and cancellation at each boundary.

**Provisional P95 goals:** added keystroke cost ≤1 ms, cached evidence
lookup ≤1 ms, EDT publication ≤2 ms, warm small compilation ≤15 ms,
basic analysis ≤5 ms, typical deep analysis ≤25 ms, post-debounce
validation ≤300 ms and save validation ≤500 ms. Measure analysis separately
from external tools. The CLI launch measurements make 15 ms an unproven
acceleration goal. Keep thresholds advisory until repeated baselines exist.
Treat stale publication, unexpected process starts on hover, unbounded
retention and failed cancellation cleanup as correctness failures immediately.

## 3.4 Decide which safety checks are feasible

Start with a bounded development experiment using the exact selected
artifact. For the 64-thread fixture, enumerate the known local indices,
follow the applicable branch for each, and identify a reachable store to
the fixed allocation. Expected witnesses are 32–63 and the empty set.
Compare with a conservative source-only experiment on the same fixture.
Require source analysis to resolve active definitions, types, entry and
control flow independently. A source finding must be labeled accordingly.
Do not silently substitute it for missing artifact attribution.

| Check | Required positive evidence | Negative or unknown control |
|---|---|---|
| Bounds | Fixed length, exact index arithmetic, reachable offending invocation and memory operation | Guard, masked index, dead store, unknown runtime length |
| Integer operations | Width, signedness, reachable zero divisor or invalid shift under applicable rules | Narrowing, wraparound, specialization and unknown operands |
| Workgroup dimensions | Resolved dimensions or specialization plus applicable target/device limit | Unknown overrides, launch-dependent shape, no device selected |
| Synchronization | Barrier scope, reachable paths and participants across a group | Uniform branch, reconvergence, early return, loop or unknown call |
| Derivatives | Applicable stage, group semantics, varying control and implicit derivative operation | Explicit gradients/LOD, uniform condition, unsupported execution model |
| Shared memory | Actual storage, alignment, lifetime and known limit | Dynamic allocation, aliasing, unknown device |
| Conflicting access | Two reachable invocations, overlapping addresses, access kinds and missing ordering | Disjoint indices, atomics, sufficient synchronization, unknown aliasing |

For SPIR-V explicitly probe `LocalSizeId`, specialization constants,
`OpSwitch`, `OpPhi`, loops, function calls, pointer aliases and optimized-away
operations. Handle `OpNoLine` and debug scope changes. Reject unsupported
instructions that affect the proof. Bound bytes, instructions, blocks,
iterations and elapsed time; record which limit ended the analysis.

Test imports with identical filenames, macros, inlined helpers, two accesses
on one line, Unicode, CRLF, unsaved overlays, stale revisions and stripped
debug data. Verify the source file against the compilation inputs and map
columns to IntelliJ offsets. A filename or generated symbol alone cannot
identify the Slang expression. Keep downstream diagnostics at their true
location when translation is ambiguous. Suppress compiler duplicates.

### Decision gate for each target × check

1. **Eligible for a production prototype:** correct operation and witnesses
   on positive fixtures, zero false positives in controls, exact source
   attribution, bounded cost and a tested cancellation path.
2. **Generated artifact only:** operation established, original expression
   ambiguous. Keep the result in development reports or the generated file.
3. **Source only:** independent source proof survives relevant variants and
   unsupported constructs are rejected. Record its scope explicitly.
4. **Blocked or inapplicable:** record missing tool, compiler defect, lost
   information, unsupported semantics or absence of executable code. Emit
   no speculative diagnostic.

Report true positives, false positives, missed applicable cases, mapping
errors, suppressions by reason and timeouts. A checker that suppresses every
case fails the positive gate. Test one deliberately incorrect location and
one corrupted artifact per decoder. Preserve the Phase 2 `Tile` regression
throughout. Use trusted safe controls for runtime tests; malformed and
out-of-bounds fixtures stay offline.

## 3.5 Release gate

The Linux backend check requires both suites. The candidate evaluator
rejects missing targets, unexpected compiler diagnostics, stale fixture
digests, duplicate artifact cases, incorrect witnesses or locations, and
missing workload metrics. The local collector recomputes percentiles from
the raw samples. Timing thresholds remain advisory. The 33-target table in
`python3 -B -m dev.verification report` records the scope of every result.

Native platform and runtime checks remain independent requirements.
Linux DXC and Naga results cannot replace Windows D3D, WebGPU execution
or macOS Metal evidence. CUDA source generation leaves NVRTC, PTX and
device behavior unresolved. Use the [specialized probes](targets/specialized/README.md)
for declaration headers, SPIR-V assembly and VM framing. The stress fixture
also guards a production decoder fix: identical repeated SPIR-V names are
accepted while contradictory names invalidate the interface.

## Upstream references

- [Slang CLI targets, capabilities and debug options](https://docs.shader-slang.org/en/latest/external/slang/docs/command-line-slangc-reference.html)
  and [public compile target enum](https://github.com/shader-slang/slang/blob/master/include/slang.h).
- [SPIR-V specification](https://registry.khronos.org/SPIR-V/specs/unified1/SPIRV.html),
  [non-semantic shader debug information](https://github.com/KhronosGroup/SPIRV-Headers/blob/main/include/spirv/unified1/extinst.nonsemantic.shader.debuginfo.100.grammar.json)
  and [SPIR-V Tools](https://github.com/KhronosGroup/SPIRV-Tools).
- [WGSL uniformity analysis](https://www.w3.org/TR/WGSL/#uniformity-analysis)
  and [out-of-bounds access](https://www.w3.org/TR/WGSL/#out-of-bounds-access).
- [HLSL group synchronization](https://learn.microsoft.com/en-us/windows/win32/direct3dhlsl/groupmemorybarrierwithgroupsync)
  and [matching shader PDBs](https://learn.microsoft.com/en-us/windows/pix/gpu-captures/shader-pdb-resolution).
- [NVIDIA PTX ISA](https://docs.nvidia.com/cuda/parallel-thread-execution/)
  and [Apple Metal Shader Validation](https://developer.apple.com/documentation/xcode/validating-your-apps-metal-shader-usage).
- [LLVM source-level debugging](https://llvm.org/docs/SourceLevelDebugging.html)
  and [LLVM language reference](https://llvm.org/docs/LangRef.html).
