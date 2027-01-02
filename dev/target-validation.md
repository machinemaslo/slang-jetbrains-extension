# Target validation and compiler evidence

See the [verification guide](verification-guide.md) for the current target
contracts, reproduction commands and evidence limits.

## What works today

Builds decode supported interfaces directly from artifacts up to 4 MiB before
scratch cleanup. Manual DXIL and C++ builds can request DXC or Clang layout
reports. GLSL and HLSL comparisons reuse successful validator products.
An explicit gutter selection identifies one vertex and one fragment entry
per project session. Publication scans the bounded diagnostic history once
when a pair is selected. It neither indexes host pipeline syntax nor invokes
compilers. Active-stage peers are published with the diagnostic revision.
Resource documentation checks the translation unit's current reports, then
uses indexed descriptor lookups. Distinct strides are informational.

Slang 2026.22 supports frontend checks for 33 outputs. The plugin enables
[19 generation targets](../README.md), including C++ and CUDA headers and
a structural check of the version 100 VM envelope. The Linux `frontend` suite checks
positive and negative fixtures and bounds median CLI time for each target.
See the [SDK benchmark](targets/sdk/benchmark.md) for isolated session reuse.
For a missing tool or an ambiguous layout, preserve editing, navigation and
resource documentation. Limit build diagnostics to the affected variant.

| Environment | Evidence available | Still to prove |
|---|---|---|
| Linux, Intel Vulkan | Real Slang builds, SPIR-V Tools, glslang, Clang, Vulkan captures | Expanded layouts and execution tests |
| Linux, Mesa Lavapipe | Software Vulkan capture and RenderDoc replay of basic and extended frames | Hosted runner parity and vendor-specific execution |
| Linux with DXC | DXIL disassembly, stage signatures, PSV0 register spaces, overlapping ranges and optional shared descriptors | Windows driver behavior and root signatures |
| Windows Actions | DXC/FXC identities, invalid HLSL rejection, disassembly and D3D11/12 WARP readback | Hardware execution and driver-specific behavior |
| macOS Actions | Apple Metal compilation, linking and paravirtual readback on Intel macOS | Physical Apple GPU behavior |
| WebGPU | wgpu 0.33 pipeline creation, rejection of invalid WGSL, four-word readback on Intel Arc and CI llvmpipe | Common fill fixture needs `immediate_address_space` |
| CUDA | Slang 2026.22, NVCC and NVRTC 12.9, CUDA header and stride checks, ptxas acceptance and rejection of an invalid instruction | Kernel execution is outside the plugin contract |
| Linux CPU | C++ ABI assertions, guarded dispatch, LLVM IR verification and guarded SDK LLVM JIT readback | Other host ABIs and standalone IR execution |
| Torch | Pinned upstream FileCheck for generated bindings and a rejected bodyless entry | PyTorch compilation, linking and execution |

Use the [fixture commands](targets/README.md) for collection, verification and
comparison. The expanded Linux compute probe with temporary DXC and NVRTC libraries emitted 15
of 24 attempted artifacts. Five common checks passed: SPIR-V validation, GLSL and
HLSL recompilation, C++ syntax and LLVM IR verification. This is one fixture,
not a target support percentage. The [workflow](../.github/workflows/target-validation.yml)
provides the three native archives and cross-platform replay required for a
release on the same main revision. Every PR and merge group runs this matrix
through **Verify changes**, including native readbacks and cross-platform
replay. Fork revisions require [maintainer review](validation.md#candidate-checks).
The workflow also runs weekly, manually and on pushes to `main` and
`revised-shader-analysis`.

[Run 52825614949](https://github.com/machinemaslo/slang-jetbrains-extension/actions/runs/52825614949)
produced 572 files for `8bc425e`. Nineteen targets emitted an artifact on at least one
host. The Stage B offline replay also reads WGSL, PTX, LLVM IR and Metal library details
from these bundles. The earlier run predates the Stage B plugin changes.

[Run 52781459316](https://github.com/machinemaslo/slang-jetbrains-extension/actions/runs/52781459316)
produced Slang 2026.22 bundles for commit `58b5788`: Linux 144 files, Windows
193 and Intel macOS 145. All three passed offline verification. Kotlin replay
checked 33 binaries: five original and five stripped stage triples plus three
SPIR-V compute layouts. Both WARP probes returned `Tile: 2 3 4 5 6 7`.
The FXC dump places the three fields at bytes 0/4/20, versus Vulkan 0/16/32.
The earlier [ARM64 job](https://github.com/machinemaslo/slang-jetbrains-extension/actions/runs/52777065563)
also compiled and linked Metal. The Windows job in that earlier run failed
inventory collection and is excluded from the verified baseline.

## Current ownership

`gpu/validation` owns pipeline definitions, matching current reports and the shared
IntelliJ inspection lifecycle. Tests mirror the feature packages.

| Package | Responsibility |
|---|---|
| `buffers` | Field and stride comparisons, synchronized capture ranges, inspection |
| `interfaces` | Location matching, draw witnesses, inspection |
| `descriptors` | Vulkan binding classification, draw witnesses, inspection |
| `spirv` | Bounded artifact decoding, indexed compiled interface and Vulkan pipeline checks |
| `directx` | DXIL/DXBC container signatures, semantic and component matching, DXIL PSV0 register ranges |

`gpu/runtime` owns capture lifetime, source verification and the single observation
walk. Its builders feed each feature. `build/validation` owns variant scheduling,
invalidation and publication. Keep those paths shared. `PipelineArtifact` selects
the decoder and compares only like formats. Register checks require DXIL.
The existing `reflection` package handles host metadata and MSBuild.

## Evidence contract for backend work

`ShaderCompiler.currentEvidence` is the publication boundary for selected pipeline
links. It returns the existing cache entry's `CompilationEvidence` only for a
successful, complete build with verified inputs and search paths, a matching
source, stage, entry, effective recipe, settings, project roots and evidence ID.
Display labels do not affect the invocation. Equivalent SPIR-V and DXIL builds
can retain the ID when their binary digests, inputs, search state and tools agree.
Restored dependency records cannot supply artifacts. Invalidation and eviction
trigger diagnostic refresh. Compiler entries own the decoded interfaces under
an estimated 48 MiB budget and a 512-entry limit. History keeps diagnostics
and IDs under a separate estimated 12 MiB budget, excluding IDE-owned objects.
Eviction leaves the recorded validation outcome intact.

`CompilationEvidence.compatibleWith` checks both effective recipes, compiler,
validator and library disk revisions, settings, and fingerprints of shared inputs. Checking
two input maps of sizes M and N costs O(min(M,N)) expected time and O(1) additional
space, assuming constant-time hash lookups and bounded digest size. A difference
can appear at the last shared input. The maps belong to the cache; publication
does not reread files or invoke a compiler. Backend rules run only after this check.

Production decoders read emitted binaries, supported source declarations and
bounded tool reports. The build engine runs validators separately. No decoder
merges frontend JSON into the emitted layout. Validation by an external tool,
observed access in a capture and host contracts each require their own evidence.
Downstream builds request the matching compiler path in the same invocation.
Reusable results require a known revision of the reported file and track the
adjacent DXIL validator for DXC. Its presence alone cannot prove invocation.
These records are session-local. If the tool cannot be identified, rebuild.

Pipeline decoders reject artifacts larger than 4 MiB before allocating a full input.
For B bytes, reading costs O(B) time and space. DirectX visits at most 64 parts
and 128 signature rows with at most 256 bytes per name. With bounded names and
expected constant-time hash lookup, matching R consumer rows takes O(R) time
and O(1) extra space. An incompatible row may be last. Buffer indexing visits
each occupied word once, at most min(128 × 64 × 4, 65536 / 4) = 16384 distinct
words per accepted record. Comparison takes expected O(reader words) time.
Nested records have a depth limit of eight. Float matrices require explicit
major order, member offsets and stride. Each matrix contributes up to 16
coordinate fields to the same 128-field budget. Fixed arrays of records share
that budget and the module-wide 8192-member and 65536-word limits. Each array
has at most 64 elements. Array expansion charges each repeated record against
the member limit before walking its children. Matrix arrays are excluded.
DXIL PSV0 accepts at most 4096 finite disjoint ranges per
stage. Sorting costs O(R log R); merging two sorted lists costs O(R + S)
time and O(1) additional space because each iteration consumes a range.
No range is expanded by its declared array count. The `sharedRegisters`
contract is opt-in: register reuse across stages can be legal.

The editor retains at most one layout dependency closure per project via a soft
reference. Importer lookup, guard evaluation and forward dependencies share
64 distinct files and a budget of 2,097,152 units, charging each file the larger
of disk bytes and cached document UTF-16 length. Index lookup and existing PSI are
outside those budgets. An exhausted budget suppresses the estimate. Changing
the active recipe invalidates rendered pages, while unchanged LSP markup
can be reused. Keep resource and navigation data available independently.

Replay reads each bundle once, hashing B bytes in O(B) time plus inventory
sorting O(F log F) for F files. The extraction allowlist per platform covers
three targets × three stages × two variants plus one compute shader, each
at most 4 MiB. The signedness, offset and length checks in the production
decoders remain mandatory even after verification.
These bounds do not measure UI latency or prove global optimality.

### Local performance reference

On the Intel Core Ultra X7 358H Linux host with Slang 2026.22 and DXC 1.10,
seven measured CLI launches per output after one warm-up gave these wall-clock
medians for `fill.comp.slang`: SPIR-V 175.7 ms, DXIL 177.1 ms, Metal 178.6 ms,
WGSL 172.6 ms, HLSL 172.9 ms and GLSL 171.9 ms. Run one process at a time,
rotating targets, with `-entry main -stage compute -O0`, an output file,
`spirv_1_5` or `sm_6_6` for binaries and `-get-dxc-path` for DXIL. These are
small samples under concurrent test load. They exclude editor staging and
publication. Keep hover process-free and measure cache hits separately.

For independent builds with fixed durations d₁…dₙ and two permits, elapsed
time is at least max(max dᵢ, Σdᵢ / 2): the longest build must finish and at most
two can run at once. A work-conserving queue has an upper bound of
Σdᵢ / 2 + max dᵢ / 2 when all jobs are ready at time zero: both workers are
busy until the last finishing job starts. Contention, cancellation, dependency
discovery and editor scheduling invalidate a fixed-duration prediction.

## Reproduce the compiler checks

On Linux, run `python3 -B dev/test_target_reflection.py -v` from the repository root.
The test uses the vcpkg compiler, `spirv-val`, `spirv-dis`, `spirv-opt` and `clang++`. Set `SLANGC`
to compare another installation. The expectations pin observations from Slang
2026.22; review changed outputs on upgrades. No generated code executes.

* **Known mismatch:** `[[vk::offset(64)]]` on `float4 tint` returned offsets
  `0/16/32` and size 48 in both CLI JSON modes. Validated SPIR-V had offsets
  `0/64/80` and stride 96. With offset 0, Slang emitted a binary successfully
  and `spirv-val` rejected overlapping fields. The plugin regression test checks
  the valid explicit layout using the artifact decoder. Keep those decorations
  authoritative for the emitted resource. Reject invalid layouts before comparison.
* `fill.comp.slang` produced `Tile` layouts for 29 of 33 named targets with
  `-no-codegen -reflection-json`. `c` rejected this shader (E36107); `cuobj`,
  `host-cpp` and `torch` could not emit JSON (E52009). These are expected failures
  for this input. No downstream compiler or device support follows from this test.
* Swapping HLSL and SPIR-V target order changed the single JSON result from
  24 bytes to 48 bytes. Use one target per CLI reflection request. Require a
  target-indexed SDK result before sharing frontend work across targets.
* A declared, unused resource appeared in frontend parameters. Frontend entry
  bindings were absent. Code generation marked it unused and the SPIR-V omitted
  its binding. Missing usage means unknown. Require artifact or capture evidence
  for a claim about a live binding.
* For a two-entry module, JSON listed both resources for each entry without usage
  flags. SPIR-V listed one distinct resource per entry. Stripping debug names
  preserved both binding numbers. A number alone cannot identify a source declaration.
* Thirty-six SPIR-V cases cover vectors, arrays, non-square matrices, nested
  records, booleans, half and double precision under four flags. Frontend and
  codegen top-level offsets matched the emitted decorations.
  With scalar or DX layout, `{float, double3, float}` reported size 36, alignment 8
  and `ArrayStride` 40. Record size and array stride are separate quantities.
  Scalar block layout was enabled in the validator for both `-fvk` modes; device
  feature availability is a separate check. These probes exceed the plugin's
  supported field types and do not extend its decoder.
* Clang checked generated C++ `Tile` offsets and size with compile-time assertions.
  This validates one host ABI. Other targets still need independent checks.

## Regression checks for backend changes

1. **Refresh native baselines on tool changes.** Run Target validation on all three systems
   for one commit. Download the bundles, verify them from that checkout and
   inspect unavailable tools and failed targets individually. Keep the current
   compiler pins until unexpected differences are classified. Require real
   Windows disassembly and Apple linking before calling those paths verified.
    Include the external-import shadowing test when checking cache identity.
2. **Replay native evidence.** `RecordedTargetTest` now checks matching and
   mismatching stage pairs, stripped variants when available, SPIR-V descriptor
   addresses and buffer offsets. Verify the recorded Actions SHA and tool
   versions before promoting new fixtures. Keep executable helpers outside replay.
3. **Review developer experience.** Missing-tool diagnoses use existing build
   output. Check localization and layout display in a live IDE when upgrading
   the platform. Keep variant switches, shared headers, ambiguous matrix order,
   cancellation, tool changes and project trust in the regression suite.
4. **Review Vulkan and DirectX together.** Exercise matrix/record offsets,
   register namespaces, stage visibility and stripped binary support. Retain
   independent SPIR-V rejection tests. Keep DXBC restricted to `sm_5_0` until
   other profiles have equivalent positive and negative Windows evidence.
5. **Stabilize editor refreshes.** In IntelliJ 262, inlay and semantic-token
   refreshes iterate open files while editor writes can change the set. The
   plugin schedules each platform callback once under background read access,
   then chains the reply outside the lock. Check null `Void` success, failure
   propagation and bulk editor opening. The separate platform startup path
   is outside this wrapper; saturation uses an initialized client.
6. **WebGPU.** Keep the portable storage-buffer fixture separate from the
   common push-constant shader. Extend to stage linking and richer layouts
   when the selected validator supports the emitted features.
7. **Metal.** Require generation, layout checks, invalid entry and MSL
   rejection, compilation and linking. Record guarded readback separately.
8. **CUDA.** Require the PTX assembler to reject a malformed program. Track
   direct NVRTC output separately from NVCC output. Check emitted source,
   reflection, architecture, prelude resolution and compiler diagnostics.
9. **Host targets.** Check generated C++ field offsets, stride, dispatch
   and an adjacent guard record. LLVM verification does not prove execution.
10. **Expand the matrix one capability at a time.** Follow the backend priorities
   below. Build matching upstream `slang-test` separately, record detected APIs
   and exclusions, and run selected upstream fixtures through plugin tests.
   Keep hardware jobs opt-in. A skipped API never counts as a runtime pass.
11. **Review before each promotion.** Run the regression and performance checks
   below. Compare cold and warm timings and allocation counts on the same runner.
   Require no extra compiler starts on cache hits or hover, no compiler work on
   the EDT, and unchanged default navigation and inspection behavior.

## Wave 10, Stage A: worker feasibility and coverage

See [probe instructions](targets/README.md#wave-10-capability-matrix-sdk-and-upstream-reflection).
The pinned compute fixture exercises frontend reflection on 33 targets and attempts
file generation on 24. Keep `exe`, `sharedlib`, `shader-sharedlib`, `host-cpp`,
`host-object-code`, `llvm-host-ir`, `torch`, `host-callable` and `host-host-callable`
frontend-only until dedicated host, binding or SDK fixtures exist. A failed fixture
does not establish backend unavailability. Header emission, assembly text and
the VM kernel header check establish generation only.

**Worker decision:** prototype isolated reuse of the global session for SPIR-V
and HLSL. Keep CLI fallback and a fresh compilation session per input revision.
In one Linux run (100 revisions per order), the two paired processes took
723–803 ms each including startup, writes and teardown. Global initialization took
146–147 ms, warm median frontend plus code generation 5.4–6.3 ms per pair,
peak RSS about 213 MiB and post-session RSS grew 152–176 KiB from first to last.
Three separate CLI pairs took 376–380 ms each including JSON output and process
startup. These workloads differ; repeat on representative projects before setting
budgets. RSS samples cannot establish a memory bound.

For R revisions and T compatible targets the probe creates R sessions per process,
links R times and requests R × T artifacts. If isolated compilation costs F + Bᵢ
per target, ideal sharing saves (T − 1)F per revision before overhead. Target-specific
frontend work can reduce that saving. Probe disk use scales with total emitted bytes;
the driver caps R at 100 and T at two. Before editor adoption require enforced
worker memory and lifetime limits, import edits, divergent defines and profiles,
cancellation, crash recovery and comparison against real project builds.

The SDK preserved target order independence for the three revisions, including
byte-identical outputs against isolated SDK sessions. Both reflection APIs missed
the explicit Vulkan offset. Use validated emitted offsets and stride for that
artifact; never promote a JSON or SDK estimate on disagreement. The upstream
reflection cases check compiler consistency. Plugin decoder coverage remains a
separate test requirement.

## Wave 10, Stage B: production builds and worker prototype

* Only manual builds read optional target details. At most 4096 bytes are read
  per relevant artifact. Unknown Metal table formats and incomplete directives
  stay quiet. No subprocess, device, or additional file read is needed for hover.
* Binary and assembly variants share their backend packing defaults. Pipeline
  evidence still requires a supported binary. DXIL 16-bit signatures require
  consistent component, precision and feature flags. A precision difference
  alone never triggers a conflict.
* The [isolated worker](targets/README.md#isolated-sdk-worker) is a Linux experiment.
  Test project imports, unsaved dependencies, specialization, cancellation and
  full diagnostic parity before considering a production transport. Keep the
  editor on the existing CLI path.
* [Specialized checks](targets/specialized/README.md) cover C++ headers, CUDA
  declarations, VM framing and SPIR-V assembly. Keep header and VM generation
  out of shader variants. The separate LLVM `host-callable` probe matches the
  WebGPU sequence and checks guard words. It does not load a saved `.ll` artifact.
  Next steps include `host-host-callable`, PyTorch runtime integration, additional
  host ABI coverage and VM execution.

## Wave 10, Stage C: editor integration

### Validation lifecycle and cache verification

`ShaderValidation` debounces target selection. Once scheduled, automatic checks
belong to individual history entries. An edit invalidates the entry and its known
consumers. Each running request also records changes that may intersect a late
depfile. A newer owner, cancelled request, or obsolete publication cannot publish
highlights. Explicit multi-variant builds retain their whole-batch revision check.

`ShaderCompiler` shares compatible validation calls before acquiring a process
permit. Variant labels, recorded command descriptions and declaration offsets
do not change the invocation. Manual artifact builds keep separate output files.
The last departing consumer cancels unfinished work. An edit closes admission to
an earlier in-flight snapshot while its existing consumers can still finish.

The cache verifies toolchain and search-path identity on reuse. A stable file
identity and change time permit reuse of a disk fingerprint. Other filesystems
require content hashing. Restored records always verify input hashes. The
UTF-8 overlay can survive a save when document and file stamps and byte counts
match and the saved file uses UTF-8 without a BOM. An uncertain save invalidates
the result. Source checks, compilation alone, independent verification, source
errors, validator rejection and unavailable tools have distinct outcomes.

Run the following from the repository root with the project's JDK:

```sh
./gradlew test --tests 'slanglsp.build.ShaderValidationTest.concurrentValidations*' --rerun
```

The test submits eight requests for one SPIR-V shader with 32 headers (about
1 MiB total), verifies a single compiler launch, warms up with ten cache hits
and logs the median, P95 and P99 of 100 more calls in nanoseconds. It then
changes defines and edits a dependency to verify two separate recompilations.
The timing covers `ShaderCompiler.compile` from an IO coroutine, including
freshness checks. It excludes debounce, IDE scheduling before the call,
publication and native compilation. Timings are observations, not CI thresholds.

Local measurements on Linux x86-64, Intel Core Ultra X7 358H, JDK 27,
IntelliJ 2026.2 test sandbox and Slang 2026.22:

| Validation cache experiment | Median | P95 | P99 |
| --- | ---: | ---: | ---: |
| Original full fingerprint pass | 3.63 ms | 4.59 ms | 8.74 ms |
| Reuse reliable disk revisions and editor stamps | 2.01 ms | 2.63 ms | 3.25 ms |
| Check hits before process admission, batch document reads | 1.22 ms | 1.60 ms | 2.62 ms |
| Skip document lookups for unchanged disk-only inputs, five runs | 1.05–1.81 ms | 1.29–3.47 ms | 1.81–4.34 ms |
| Also group negative lookups by directory, final suite and focused rerun | 0.52–0.67 ms | 0.73–0.85 ms | 0.80–0.93 ms |

The baseline launched two processes for the concurrent requests. The revised
test also varies the display label and navigation offset and requires one launch.
The disk-only shortcut improved the median; the tail samples overlap. Filesystems
without reliable change times still need the full content check. The 3.47 ms
P95 occurred in a wider suite; the isolated rerun measured 1.51 ms. The proposed
2 ms cache target is not a guaranteed upper bound.

`CompilerDependencyTest.repeatedLookupsAcrossIncludeRootsDetectNewShadows`
isolates one additional cost: 64 headers with 15 alternative search locations
each. The original per-path check measured 2.00 ms median and 5.82 ms P95.
Grouping misses by directory with `DirectoryMisses` measured 0.09 ms median and
0.18 ms P95 in the same local test. A new shadow file must change the search
revision. Existing paths and dangling symlinks require individual checks.

### Editor checks

* Shader Builds explains each selectable target's tools or output. Direct
  SPIR-V emission is available for binary and assembly. Test both imported
  aliases and canonical target names across Apply and Reset.
* The layout viewer and documentation share packing defaults. A Vulkan push
  constant on `ConstantBuffer<T>` uses std430 for Vulkan and cbuffer packing
  for DirectX. Skip unsupported layouts and reject conflicting captured offsets.
* [Linked shader checks](../README.md#check-linked-shaders-together) use
  current artifacts from the same effective recipe. No target pair is
  presumed to share an ABI. Missing or ambiguous evidence stays quiet.
* Validation groups and compares diagnostics off the UI thread. A single
  snapshot supplies both active diagnostics and inactive variant errors.
  With expected constant-time map access, grouping and comparison are linear
  in report count, diagnostic count and processed text including variant keys.
  UI publication touches changed rows and restarts analysis for affected files.
  The annotator retrieves one snapshot per file and never invokes the compiler.
* `ResourceBenchmarkTest.warmLookup` measures 101 batches of 4096 lookups
  after 32 warm-up batches. A separate 10,000-call sample reports individual
  percentiles including timer overhead. Neither test measures UI queueing or
  time waiting for the read lock. Check both navigation
  directions and ensure repeated queries do not resolve files again.

## Wave 11: check generated outputs

`build/engine` checks a nonempty output inside the existing compiler permit,
before moving a manual artifact or deleting validation scratch files. The same
path serves automatic validation, explicit variants and manual builds. A confirmed
rejection prevents publication and points to the source entry. The generated
line number stays in the tool excerpt. Missing tools, incompatible options,
unknown exits and timeouts leave compilation usable. Build shows the reason;
explicit validation marks partial coverage. Editor and Problems diagnostics
remain separate from the tool log. Derived pipeline warnings require current
matching builds; they never become cached compiler errors.

| Output | Independent check in the plugin |
|---|---|
| SPIR-V, SPIR-V assembly | `spirv-as` preserves the assembly version; `spirv-val` targets Vulkan 1.2, or 1.3 for SPIR-V 1.6. Scalar block layout is permitted. |
| DXIL, DXIL assembly | `dxa` assembles a scratch binary; `dxv` writes a separate signed product. Manual builds read `dxc -dumpbin` layouts for binaries. Verified listings use the original DXC definitions, since reassembly removes names. |
| DXBC, metallib | `fxc /dumpbin` or `xcrun metal-objdump` checks readability only. |
| DXBC assembly, metallib assembly | No independent IDE validator. The native fixture harness compares listings against disassembly of the corresponding binary. |
| GLSL, HLSL | `glslangValidator` compiles for Vulkan 1.2; `dxc` uses the requested stage and shader model (6.6 by default), enabling native 16-bit types where applicable. |
| WGSL, Metal | `naga` validation or `xcrun metal` syntax checking. Simple single-entry declarations can supply separate pipeline comparisons. |
| CUDA, PTX | `nvcc` compiles to temporary PTX; `ptxas` uses the emitted `sm_` architecture for PTX builds. |
| C++, LLVM shader IR | `clang++` checks syntax or emits scratch LLVM IR to force record layout for manual builds. `opt -passes=verify` checks LLVM modules. |

Source checks recognize fixed Slang preambles and skip unknown directives.
Native headers must match the compiler installation outside the project.
The plugin never links or executes generated programs. Tool success cannot
establish device support. The cache key includes tool paths and file revisions,
target/profile and decoding mode. Transient failures retry; native checks with transitive prelude headers
also rerun because those headers are absent from Slang's dependency file.

### Bounds and verification

On Linux with DXC (`dxc`, `dxa`, `dxv`), SPIR-V Tools, glslang, Clang,
LLVM `opt`, NVRTC and `ptxas` available to the IDE, run the strict production
path test. It fails on any skipped check across nine recipes and requires
24-byte `Tile` records from Clang and both DXIL outputs.

```sh
SLANG_VERIFY_OUTPUT_TOOLS=1 ./gradlew test --tests '*ShaderCompilationTest.installedToolchainChecksEverySupportedLinuxFixtureWithoutSkipping'
```

* With two permits and at most two sequential tool invocations per entry
  (assembly and verification, or DXIL verification and layout dump), eight
  automatic checks request at most 16 auxiliary invocations. Each has a five-second timeout. This bounds
  requested validator wait time to 80 process-seconds per batch, excluding
  compilation, startup and teardown. It is not a wall-clock guarantee.
* Tool lookup considers at most 128 distinct absolute PATH directories per name.
  Validation skips artifacts over 16 MiB; source screening stops at 8 MiB and
  pipeline decoding at 4 MiB. The runner drains both streams, retaining at most
  16,384 characters per process or 1,048,576 for layout dumps. External tool
  memory and scratch disk usage are outside those limits.
* SPIR-V stage expansion traverses at most 12 type steps, 64 locations per
  declaration and 4,096 extra locations per module. Unknown spans suppress
  uncertain comparisons. Descriptor counts may differ; disjoint push ranges
  and separate Metal or DirectX stage bindings may be legal.
* Regression controls include a valid `vk::offset(64)` and an overlapping
  `vk::offset(0)` accepted by Slang. The latter requires Vulkan-specific
  validation. Test automatic repair, explicit inactive warnings, missing and
  replaced tools, and record mismatches where the differing fields are unused.
  Run the native matrix again before promoting Windows or Apple coverage.

## Backend review checklist

1. **Establish evidence boundaries first.** Give one owner the build-result contract,
   cache identity and invalidation. Key facts by compiler and downstream versions,
   effective flags, target, profile, stage, entry, specialization, dependency digests
   and resource context. Preserve provenance per fact: declaration, emitted artifact
   or observed access. Only compare matching contexts. On disagreement, suppress
   JSON-only inferences and retain both facts for debugging. Test stale results,
   target switches, missing fields, malformed JSON, duplicate addresses and cancellation.
   Keep the current artifact checks working with JSON disabled.
2. **Prove two backends end to end.** In parallel after step 1:
   * Build owner: centralize target/profile/format validation, settings and import;
     probe installed tools outside highlighting. Distinguish frontend, generation,
     independent validation and execution. Keep unsupported outputs out of automatic saves.
   * Vulkan owner: preserve direct SPIR-V checks, compare GLSL via glslang and
     SPIR-V Tools, exercise layout flags and replay the two local captures.
   * DirectX owner: verify Linux DXC availability and actual DXIL signatures, masks,
     register kind, index and space. Test legal `t0`/`s0` overlap, conflicts within
     one namespace and stripped reflection. Use Windows for FXC/DXBC and WARP.
   * Layout owner: test storage versus constant buffers, matrix orientation, arrays,
     nested types and explicit offsets. Feed verified context into packing and hovers.
     An ambiguous declaration must stay quiet. Require explicit shared-host contracts
     before comparing different targets.
3. **Review the integration before adding backends.** One integrator updates the
   shared build and plugin registrations. Validate current-source navigation, active
   variant switching, missing-tool behavior and unchanged Vulkan replay. Run the full
   `test` task, focused `renderDocTest` and `benchmarkGpu` checks in `validation.md`.
   Measure cold builds, repeated edits and memory before considering a native worker.
4. **Expand by available independent checks.** WGSL: Tint or Naga, then Dawn/wgpu
   on Intel Vulkan. Metal: MSL generation here, Apple compiler and device on macOS.
   CUDA: NVCC and NVRTC compilation plus PTX assembly on Linux. CPU: Clang ABI
   assertions, LLVM verification and isolated, controlled execution fixtures.
   Keep host and shader outputs distinct. Add VM, PyTorch, headers, callable and
   intermediate formats only with dedicated fixtures and a working toolchain.
5. **Promote each capability separately.** Require positive and negative fixtures,
   a missing-tool case and a recorded tool version. Store platform-produced fixtures
   for Linux regression tests. Report native execution separately. Do not infer
   validation from an exit code, an advertised target or a translated runtime.
