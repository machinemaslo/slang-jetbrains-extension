# Target validation: evidence and implementation order

## What works today

The pinned Slang 2026.22 registry recognizes 33 outputs. Shader Builds exposes
[16 generation targets](../README.md), including source, binary and assembly variants.
For a missing tool or an ambiguous layout, preserve editing, navigation and
resource documentation. Limit build diagnostics to the affected variant.

| Environment | Evidence available | Still to prove |
|---|---|---|
| Linux, Intel Vulkan | Real Slang builds, SPIR-V Tools, glslang, Clang, Vulkan captures | Expanded layouts and execution tests |
| Linux with DXC | DXIL disassembly, stage signatures, PSV0 register spaces, overlapping ranges and optional shared descriptors | Windows driver behavior and root signatures |
| Windows Actions | DXC/FXC identities, invalid HLSL rejection, disassembly and D3D11/12 WARP readback | Hardware execution and driver-specific behavior |
| macOS Actions | Apple Metal compilation, linking and paravirtual readback on Intel macOS | Physical Apple GPU behavior |
| WebGPU | wgpu 0.33 pipeline creation, rejection of invalid WGSL, four-word readback on Intel Arc and CI llvmpipe | Common fill fixture needs `immediate_address_space` |
| CUDA | Slang 2026.22 + NVRTC 12.9 PTX emission, ptxas acceptance and rejection of an invalid instruction | NVCC source path and NVIDIA device execution |
| Linux CPU | C++ ABI assertions, guarded dispatch, LLVM IR verification and guarded SDK LLVM JIT readback | Other host ABIs and standalone IR execution |
| Torch | Pinned upstream FileCheck for generated bindings and a rejected bodyless entry | PyTorch compilation, linking and execution |

Use the [fixture commands](targets/README.md) for collection, verification and
comparison. The expanded Linux compute probe with temporary DXC and NVRTC libraries emitted 15
of 24 attempted artifacts. Five common checks passed: SPIR-V validation, GLSL and
HLSL recompilation, C++ syntax and LLVM IR verification. This is one fixture,
not a target support percentage. The [workflow](../.github/workflows/target-validation.yml)
is independent of release gates. It runs on selected PR changes, weekly and
by manual dispatch once installed on the default branch. PRs run harness tests
only. Pushes to `revised-shader-analysis` trigger the native matrix.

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

`ShaderCompiler.currentEvidence` is the publication boundary for explicit pipeline
links. It returns the existing cache entry's `CompilationEvidence` only for a
successful, complete build with verified inputs and search paths, a matching
source, stage, entry, effective recipe, settings and project roots, and the same
decoded artifact instance. Restored dependency records cannot supply artifacts.
Edits, replacement and eviction invalidate that evidence and request publication
again. The 512-entry compiler cache therefore bounds the number of builds eligible
for comparison even when the validation history contains more reports.

`CompilationEvidence.compatibleWith` checks both effective recipes, compiler and
library disk revisions, settings, and fingerprints of shared inputs. Checking
two input maps of sizes M and N costs O(min(M,N)) expected time and O(1) additional
space, assuming constant-time hash lookups and bounded digest size. A difference
can appear at the last shared input. The maps belong to the cache; publication
does not reread files or invoke a compiler. Backend rules run only after this check.

The production decoders read emitted SPIR-V, DXIL and DXBC. They do not run `spirv-val` or
merge frontend JSON into the emitted layout. Validation by an external tool,
observed access in a capture and host contracts each require their own evidence.
Downstream builds request the matching compiler path in the same invocation.
Reusable results require a known revision of the reported file and track the
adjacent DXIL validator for DXC. Its presence alone cannot prove invocation.
These records are session-local. If the tool cannot be identified, rebuild.

Both decoders reject artifacts larger than 4 MiB before allocating a full input.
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

## Remaining implementation order

1. **Refresh native baselines on tool changes.** Run Target validation on all three systems
   for one commit. Download the bundles, verify them from that checkout and
   inspect unavailable tools and failed targets individually. Keep the current
   compiler pins until unexpected differences are classified. Require real
   Windows disassembly and Apple linking before calling those paths verified.
   Retain the external-import shadowing test: its cache identity assertion
   failed once and passed on rerun.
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
   direct NVRTC output separately from NVCC output. Verify on NVIDIA hardware
   before claiming device execution.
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
  host ABI coverage, VM execution and native NVIDIA readback.

## Wave 10, Stage C: editor integration

* Shader Builds explains each selectable target's tools or output. Direct
  SPIR-V emission is available for binary and assembly. Test both imported
  aliases and canonical target names across Apply and Reset.
* The layout viewer and documentation share packing defaults. A Vulkan push
  constant on `ConstantBuffer<T>` uses std430 for Vulkan and cbuffer packing
  for DirectX. Skip unsupported layouts and reject conflicting captured offsets.
* The optional [host contract](../README.md#check-linked-shaders-together)
  checks an explicit stride or field offsets against each current SPIR-V
  buffer independently. No target pair is presumed to share an ABI. After
  indexing reports, each host link visits at most the reports at its two
  endpoints, with at most 128 field lookups per visit. There are at most
  256 links and 4096 history slots. Missing or ambiguous evidence stays quiet.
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
   CUDA: NVRTC/PTX locally when installed, execution on NVIDIA. CPU: Clang ABI
   assertions, LLVM verification and isolated, controlled execution fixtures.
   Keep host and shader outputs distinct. Add VM, PyTorch, headers, callable and
   intermediate formats only with dedicated fixtures and a working toolchain.
5. **Promote each capability separately.** Require positive and negative fixtures,
   a missing-tool case and a recorded tool version. Store platform-produced fixtures
   for Linux regression tests. Report native execution separately. Do not infer
   validation from an exit code, an advertised target or a translated runtime.
