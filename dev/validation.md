# GPU test selection and CI

## Contributor verification

From a trusted checkout with Python 3.12 or newer (`python` or `py` on Windows):

```sh
python3 -m dev.verification doctor
python3 -m dev.verification list
python3 -m dev.verification plan
python3 -m dev.verification run
python3 -m dev.verification report
```

The default runs the candidate suites assigned to your OS, except combined
replay, which needs bundles from all three platforms. Missing prerequisites
fail the run. Use `run engine metrics ranges` for a quick harness check on
Linux. `run --target cuda` or `run --target spirv` selects a group of suites
including the strict IDE validator tests. Run Windows targets such as `dxil`
on Windows and Apple targets such as `metal` on macOS. `list --json` includes
the required checks per target and platform. See [candidate setup](#candidate-checks)
before running the full plan. Inspect `build/verification/summary.md`.
`results.json`, `coverage.json`, `environment.json` and `report.html` describe
the last invocation; logs and fresh evidence are separated by run ID.
`plan --base origin/main` explains which suites tracked changes might affect.
This preview does not skip jobs. An unknown change selects the full inventory.
These are local diagnostics and cannot approve a release.

`list --json` exports `suites` and the required candidate `checks`. `plan mcp` shows
prerequisites without running tests. Plans can query installed tool versions.
`run fast` invokes Gradle and needs a compatible JDK (CI uses 25); `run plugin`
also needs vcpkg and can download build dependencies. `doctor` lists detected
tools and checks managed installations. Because Gradle tasks share outputs,
the CLI rejects a second `run` in the same checkout. Wait for the first run
to exit before launching another or invoking Gradle directly.

IDE tests start separate JVMs. On Linux with systemd, you can limit the
whole process group and prevent reuse of a Gradle daemon outside the scope.
For example, with at least 6 GiB available for this check:

```sh
systemd-run --user --scope -p MemoryHigh=5G -p MemoryMax=6G -p MemorySwapMax=1G \
  env GRADLE_OPTS='-Dorg.gradle.daemon=false -Dorg.gradle.workers.max=1' \
  python3 -m dev.verification run --check plugin-ubuntu-latest
```

Missing prerequisites, blocked dependencies, failures and timeouts produce nonzero exits. Ctrl+C cancels
the run.

For offline consistency checks, use `python3 -m dev.verification replay DIR`
with one or more unpacked target bundles. The command uses the bounded data
reader and never executes recorded commands. A consistent bundle can contain
failed or unavailable probes. See [evidence limits](verification-guide.md).

### Managed toolchains

Use a trusted checkout and a **private cache**. `provision` with no package
names selects Slang, vcpkg and validators, plus DXC, Naga, WebGPU, RenderDoc and
CUDA on Linux. On Linux review NVIDIA's license first, then use
`provision --reviewed-cuda-license` if you agree. Supply explicit package
names to install a subset. It never installs system packages.
`SLANG_VERIFY_CACHE` overrides the platform cache directory printed by `doctor`.
Do not share a writable executable cache with untrusted contributors or jobs.
Download hashes are pinned in this checkout. Local inventories detect accidental
changes; another writer could replace both a package and its inventory.
If verification reports corruption, remove only the indicated package directory
and run the provisioning command again.

| Command after `python3 -m dev.verification` | Requirements and effect |
|---|---|
| `provision slang` | Slang 2026.22 SDK on Linux, Windows or macOS, x86-64 or Arm64. Reuses a matching vcpkg download when present. A compatible `SLANGC`, PATH or project vcpkg installation also works without provisioning. |
| `provision vcpkg` | Git, platform bootstrap dependencies and a compiler toolchain. Checks out the repository baseline. `run plugin` uses it when `VCPKG_ROOT` is unset. |
| `provision validators` | Builds SPIR-V Tools and glslang once with pinned vcpkg. Needs native build tools (CMake, Ninja and a C++ compiler); allow space for the build tree. Existing compatible PATH tools work without this step. |
| `provision dxc` | Official DXC v1.10.2611, Linux or Windows x86-64. Windows WARP still requires Visual Studio and the Windows SDK. |
| `provision naga` | Linux x86-64. Build the pinned Naga CLI 30.0.2 with Cargo and its packaged lockfile. Use a current stable Rust installation. |
| `provision webgpu` | Hash-pinned wgpu 0.33.0 and dependencies. Linux x86-64 CPython 3.12–3.14 with `venv` and `ensurepip`. A Vulkan adapter or software implementation is needed at runtime. |
| `provision renderdoc` | RenderDoc 1.47 on Linux x86-64. Requires `ar` to unpack the pinned private libffi6 dependency for embedded Python. The upstream build requires XCB and a display; use `xvfb-run -a` on a headless host. |
| `provision cuda --reviewed-cuda-license` | Only after reviewing and accepting [NVIDIA's license](https://docs.nvidia.com/cuda/eula/). Linux x86-64, Python 3.12–3.14 and a CUDA 12.9 compatible host compiler (e.g. GCC 13). Installs pinned NVCC, CCCL, headers, NVRTC and ptxas. |

Provisioning uses the user cache across checkouts. Repeating a command verifies
the cached files. The compiler archive and wheel locks select the platform and
ABI. The mutable vcpkg checkout is checked against the baseline commit. Use
`run` to get the managed PATH and library paths in child processes. Direct
`./gradlew` and shell commands retain the original environment. Supply JDK 25,
Clang/LLVM (`clang++`, `opt`), Xcode or the Windows SDK through
the relevant platform installation. The IDE's WGSL validator uses Naga.

### Backend checks

```sh
python3 -m dev.verification plan backend.spirv backend.hlsl
python3 -m dev.verification run backend.spirv backend.hlsl
python3 -m dev.verification run backend.cpu backend.webgpu backend.cuda
python3 -m dev.verification run reflection specialized
python3 -m dev.verification run native
python3 -m dev.verification run extended
```

Focused checks write diagnostics under `build/verification/evidence/<run-id>/`.
`backend.cuda` requires NVCC, the NVRTC stride controls and PTX assembly
controls. `native` runs the current platform's full `--ci` collection.
On Linux this selects `extended`, including CPU,
WebGPU and CUDA probes. These last two produce replayable `manifest.json`
bundles. See [platform prerequisites](targets/README.md) for Windows developer
shell setup, macOS SDKs and individual validation requirements.

The target workflow uses `--provider github` for the portable harness and
publishes its report and logs. That provider runs inside the current runner.
For PRs, the CLI allows software Vulkan replay and stability on GitHub-hosted
runners. Native platform collection runs in separate read-only matrix jobs.
Workflow review remains essential because PRs can modify code. No external account,
personal runner or hardware allocation is required for CI.

### CUDA and PTX

Use `run --target cuda` on Linux. The compiler probe and IDE checks need
the Linux validators listed in `plan --target cuda`, a compatible JDK and
vcpkg. The managed DXC SDK supplies the assembler library. If `dxa` is
absent, `output-tools` compiles a small adapter using `IDxcAssembler`.
No CUDA driver, physical device or external session is involved.
The multi-record fixture still checks frontend offsets, stride and assembly.
These checks make no claim about kernel execution.

## Gradle entry points

Run `python3 dev/check_tasks.py` from the repository root on Linux to check the public
task graphs independently. Gradle writes JUnit XML to `build/test-results/<task>/` and HTML
to `build/reports/tests/<task>/`. Archive `test` results before invoking `test` again with a filter.

Plugin test tasks also check worker stderr. An uncaught JVM thread exception or
an IntelliJ `ERROR: Unhandled exception in …` / `ERROR: Uncaught exception in …` report
fails the Gradle task even when JUnit reports every test passed. Search the task log for
`Uncaught background exceptions` and the named thread. Handled warnings, including the
malformed YAML fixture, remain visible without failing the task.

| Test task | JUnit selection | Additional inputs |
|---|---|---|
| `fastTest` | `fast` | Kotlin sources, bundles, test resources and playground fixtures |
| `gpuTest` | `gpu & (fast \| platform)` | IDE test sandbox and worker helpers |
| `test` | All except `renderdoc`, `benchmark` and `gpuValidation`, including untagged tests | Native installation, manifest and compiler, language server and formatting fixtures |
| `renderDocTest` | `renderdoc & !windowsReplay` | [Prepared captures, bindings and replay](playground/README.md); both basic and extended cases must pass |
| `windowsReplayTest` | `windowsReplay` | Native Windows replay of three trusted frames; fails on missing input or skipped test |
| `benchmarkGpu` | `gpu & benchmark` | Sets `SLANG_GPU_BENCH=1` and `SLANG_GPU_SCALE=1`; optional `SLANG_GPU_SOURCE` and capture fixtures |

Use one cost tag per test. `gpu` selects the feature independently. For a class with mixed costs,
put only `gpu` on the class and cost tags on individual methods. Live replay and benchmarks run
fresh even when the configuration cache is warm.

For the migration check on Linux with OpenJDK 27 and IDEA `262.8665.258`, a small Kotlin test
edit took 1.9 s for `fastCheck` and 14.9 s for the subsequent `gpuTest` (wall time, one run
each, warm configuration cache). `VCPKG_ROOT` was unset and the native tools and RenderDoc
were excluded from `PATH`. These measurements are local observations, not CI thresholds.

See [target validation](target-validation.md) for the package boundaries, compiler
reflection regression tests and backend review checklist.

## Shader validation costs

Run `./gradlew benchmarkGpu --tests '*GpuScaleTest.repeatedPipelineDraws'` to measure
observation construction and cached stage-conflict lookup separately. The fixture repeats
one incompatible vertex/fragment pair for 10,000 and 100,000 draws and checks that the
index retains one witness at the first draw. Construction starts with an existing
`CaptureHistory`. Lookup excludes source verification, PSI and rendering.

The following bounds count word operations, assume expected constant-time hash table
access, and treat names and shader stages as bounded. Long strings add their actual
hashing, comparison and formatting costs. Lower bounds are worst-case input arguments
for exact checks on unsorted inputs, without a precomputed answer.

| Operation | Expected upper bound | Lower bound argument |
|---|---|---|
| Read a compiled module of W words with F expanded fields | O(W + F) | A sequence of constant-size declarations can encode an essential final decoration. Reading the binary and emitting the field data takes Ω(W + F) in the worst case. The parser stops at the first function. |
| Index a buffer with F occupied scalar words and check R synchronized ranges | O(F + R) | Any unchecked word can overlap another field; any unchecked range can contain the sole mismatch. This gives Ω(F + R) for a fresh record and independent ranges. Widths are bounded by four words per access. Padding consumes no index entries. |
| Compare two indexed descriptor maps of sizes A and B | O(min(A,B) + K) for K reports | A single collision can occur at any unexamined key of the smaller map. Probing each such key and emitting the reports requires Ω(min(A,B) + K) in the worst case. |
| Check a stage pair with I indexed fragment inputs | O(I) | Only the last input may differ. With no cached comparison, all I inputs may be necessary. Repeated draws reuse the recorded pair. |
| Look up the first cached stage conflict by shader ID | O(1) | Returning a result needs Ω(1) work. A full inspection also checks source freshness and traverses relevant contributors and witnesses. |

For E captured events, A accesses, B reflected bindings, S signatures, and Q input
locations visited across distinct stage pairs, stage and descriptor indexing takes
O(E + A + B + S + Q) expected work. The existing observation pass visits each event
once. An adversary can put the sole conflicting draw last; the scan is linear in E even
when every draw uses the same pair. Source remapping reuses the capture index. Comparing
an editor buffer with its recorded source can cost Θ(T) for T characters.

For V configured variants, P visited variants, D changed files, and C candidate
occurrences, automatic scheduling adds O(V + P·D + C) work on top of dependency
discovery and branch evaluation. The scheduler retains skipped results up to the
history limit. It shares a two-permit compiler semaphore with manual builds. For
independent uncached compiler jobs of durations tᵢ, even an ideal two-worker schedule
takes at least max(max tᵢ, Σtᵢ/2). FIFO priority cannot guarantee this optimum for
unknown job durations. Neither the model nor the benchmark establishes a minimum
wall-clock time for the entire IDE, compiler, or validation pipeline.

## Local production workload checks

Use Python 3.11+ and the project's Gradle JDK. The tasks below use separate
IDE sandboxes and run serially. They do not run during `check` or publish artifacts.
For the complete run, first prepare [both playground captures](playground/README.md)
and install RenderDoc. Set `SLANG_PREVIEW_COMPILER` to a trusted absolute `slangc` path
to exercise shader replacement; omitting it leaves the replacement count at zero.

```sh
# Synthetic and fault checks without replay
python3 dev/gpu_validation.py --tier large --suite gpuScaleTest --suite gpuStressTest --suite gpuFaultTest

# Five bounded test suites with playground replay
python3 dev/gpu_validation.py --tier extreme --jfr

# Local endurance gate; repeat --engine for additional trusted inputs
python3 dev/gpu_validation.py --tier extreme --seconds 28800 --engine /path/to/trusted.rdc --require-evidence
```

Direct invocations write `build/gpu-validation/<run-id>/report.json`. The verification
runner keeps `report.json` in its `stability` evidence directory. Run one invocation
at a time per checkout because Gradle shares XML output directories. `--offline` applies
to Gradle dependency resolution. `--jfr` collects one recording per worker (up to 256 MiB
each); keep recordings private because they may contain source paths and process details.

| Task | Evidence |
|---|---|
| `gpuScaleTest` | Checks each read against a last-writer oracle, partial writes against a cell model, copy chains, shared include invalidation and merged navigation destinations. |
| `gpuStressTest` | Interleaves 100,000 requests across independent reducer states and rotates 1,000 synthetic files through registry and retention. |
| `gpuFaultTest` | Runs existing replay worker, cancellation, damaged cache, preview and discovery regressions. Some worker tests require Linux. |
| `gpuIdePerformanceTest` | Measures 101 warm samples in an IntelliJ test editor. Compares insert p95 with a capture disabled and enabled; allows 1 ms additional latency. Checks replay, compiler and discovery counters. |
| `gpuEngineTest` | Replays trusted captures, validates both directions of the event index and rejects verified matches in an empty workspace. Direct Gradle runs require `SLANG_GPU_ENGINE_CAPTURES` as a platform path list. |
| `gpuSoakTest` | Reopens projects, edits and restores documents, checks usage hints, samples images and optionally replaces shaders and checks restoration. |

`small`, `medium`, `large` and `extreme` start at 1,000 events and grow tenfold per tier.
Extreme uses a 5 GiB worker heap, 1 million events, 5 million edges and 100,000 resources.
Separate workloads use 100,000 prepared shader sources and up to ten captures with 512
distinct navigation targets each. Allocation counters cover the measuring thread only.

`checksPassed` requires successful Gradle execution, passing cases and expected metrics.
Skipped cases fail the selected suites. `--require-evidence` also fails for omitted suites, missing external replay,
a tier below extreme, or fewer than eight hours, 100 project sessions, 10,000 edit/restore
cycles, 20,000 usage lookups and 5,000 replacement checks. The runner compares SHA-256 digests
with the two local playground files; verify engine provenance separately. Use `--seconds 86400`
for a 24-hour follow-up. After two warm-up samples and ten more samples about a minute
apart, the soak compares five-sample medians against the first post-warm-up window.
Limits are 128 MiB additional heap after requesting GC, 16 threads, two child processes
and 32 file descriptors where supported. Inspect RSS and JFR separately for native growth.

These checks do not measure screen painting, interactive CLion behavior, or the overhead
of the entire plugin compared with a clean IDE. Review real project traces, GPU/driver
coverage and platform-specific replay separately before making a readiness decision.

## Coverage across suites

The original `test --test-dry-run` inventory contained 607 cases. Parameterized methods expand
into individual invocations during execution, so compare the class and method names in Gradle's
test log as well as the XML display names.

- `ResourceGraphTest` keeps the source and trace cases. `indexedLinksExpireOnUnsavedEdits`
  and `navigateCapturedPlayground` moved to `ResourceNavigationTest`. The latter runs against
  the repository fixtures in a temporary project on every OS.
- `benchmark` and `reportWorkspaceLinks` moved to `ResourceBenchmarkTest`, together with the
  extracted `warmLookup` measurement. `GpuScaleTest` runs under `benchmarkGpu`.
- `ResourceVersionsTest`, `RuntimeBufferTest` and `ShaderResolutionTest` moved to `gpu.runtime`.
- `CaptureWorkspaceTest` and `CaptureEvidenceTest` keep their functional assertions.
  `CaptureBenchmarkTest.runtimeLookup` measures cached queries separately.
  Run `./gradlew benchmarkGpu --tests '*GpuScaleTest.remapRecordedHistory'` to compare
  rebuilding the resource timeline with reusing it for a new source mapping. The synthetic
  frame alternates 50,000 writes and 50,000 reads of one texture. This isolates history and
  shader matching; it excludes PSI, editor presentation, compilation and replay.
  Use `--tests '*GpuScaleTest.scale'` to measure one writer with up to a million readers.
  `connections` builds history and a source mapping. `editorIndexes` builds both
  directions. For dense captures, reader events use contiguous slices of the recorded
  connections; only the writer index needs a separate ordering. `reusedIndexes` binds
  the existing indexes to a mapping. None of these cases creates every per-event navigation record.
  Use `--tests '*GpuScaleTest.mappedEditorProjection'` for repeated reads from a single
  verified output. `cold` includes history, access grouping, both indexes and editor rows
  from decoded metadata and prepared sources. `projection` reuses the recorded data.
  `editAndUndo` invalidates the reader and restores it, checking that the previous writer
  loses its links and that all verified connections return. `navigation` expands the
  representative evidence for that destination. These cases exclude replay, PSI and painting.
  Use `--tests '*GpuScaleTest.bindingPopup'` to measure preparation of 128 and 100,000 packed
  descriptors with a single accessed slot at the end. `lastPage` materializes the final
  64 rows from a prepared model. Neither measurement includes painting or replay.
  Each case warms up three times. `allocatedBytes` is the average allocation on the measuring
  thread per sample; `peakPoolBytes` sums JVM heap pool peaks and includes other live objects.
  `ResourceBenchmarkTest.benchmark` measures a full static join separately from a single
  producer edit with an updated trace. `incremental` starts with extracted facts, checks
  that only one trace was joined and verifies that the last unrelated file retained its
  original links. It uses five warm-ups and 41 samples.
- Linux runs fake worker and session tests, including the unsupported capture preflight. macOS
  checks unavailable replay. The software check supplies `SLANG_RENDERDOC_VKCUBE`
  and `SLANG_PREVIEW_COMPILER` for launch and live editing. A separate manual
  `windowsReplayTest` diagnostic requires trusted `SLANG_RENDERDOC_WINDOWS_FRAMES`;
  the hosted Windows contract uses fresh WARP results.
- Linux runs `SLANG_REFLECTION_CONTRACT_TESTS=1` and a separate `test -PmcpSmokeTest=true`.
  Windows runs `SLANG_MSBUILD_FIXTURE_TESTS=1` with `--tests '*MsBuildReflectionTest'`.
  Linux also enables `SLANG_PACKING_BENCH`, `SLANG_PACKING_EXHAUSTIVE` and `SLANG_REFLECTION_BENCHMARK`.

## Regression checks

- `ResourceGraphTest` extracts the framebuffer, descriptor binding and producer pipeline
  from separate files. Cross-file inference is limited to sibling files in one content root
  with an unambiguous framebuffer setup and pipeline namespace. The final pipeline symbol
  must match both the filename (`name.slang` or `name.frag.slang`) and a unique fragment
  entry, ignoring case. This convention supports probable inference only. Tests cover
  conflicting stages and entries, shared declaration offsets and independent trace certainty.
- `ResourceNavigationTest` checks cached navigation during indexing and a fresh snapshot after
  returning to smart mode. The playground adds C++ and the trace separately. Only the trace
  establishes verified navigation in that fixture.
- `ShaderResolutionTest` checks that static and reflected endpoints agree on addresses and
  reject conflicting declarations.
- `CaptureWorkspaceTest` uses both Vulkan captures. An unrelated shader leaves the snapshot
  available. Editing Fill temporarily hides only the extended frame. A competing copy of
  Resolve invalidates navigation in both directions until source identity is unambiguous.
  For a renamed source, creating a duplicate outside the IDE or editing an existing file
  into a duplicate also hides navigation while the inventory rechecks its digest.

## Candidate checks

Start with the check name in the candidate summary. On the corresponding OS:

```sh
python3 -m dev.verification plan --check fast
python3 -m dev.verification run --check fast
python3 -m dev.verification report
```

`--check` selects the same suites as the hosted job. Provision its tools first.
For `fixtures-x64-linux`, set `SLANG_UPSTREAM` to the pinned [Slang checkout](targets/README.md#wave-10-capability-matrix-sdk-and-upstream-reflection)
with `tests/reflection` and `tests/autodiff` (CI uses `.ci/slang`). For
`replay`, set `SLANG_TARGET_BUNDLES` to the parent of all three unpacked
`target-validation-<triplet>-<sha>` directories at the checkout revision.
`plan` and `quality` are GitHub-only checks.

Run `python3 -m unittest dev.verification.test_gate` for candidate failure
simulations and `python3 dev/check_workflow.py` with Bash and PyYAML for
workflow wiring, fork approval, release preflight and promotion checks.

Every PR and merge group must pass `candidate` for the current revision:

* **Verify changes** runs fast tests, Qodana, Linux/Windows/macOS builds and
  tests, MSBuild and MCP integration, and Plugin Verifier.
* **Validate shader backends** runs the harness, all three native jobs,
  independent checks and Kotlin replay. Windows requires D3D11 and D3D12 WARP.
  macOS requires readback from both Metal libraries. Linux verifies CPU and
  WebGPU execution and CUDA compilation and assembly.
* **Performance and stability** runs benchmarks and creates two fresh Vulkan
  captures on Mesa. These feed IntelliJ replay and five medium test suites
  covering scale, stress, faults, IDE latency and engine replay.

The `candidate-<sha>` artifact contains `summary.md` and `results.json`.
For each required check, the gate matches GitHub job results and the current
run's artifact inventory. Each CLI report must match the repository, run ID,
revision, OS and complete ordered suite plan. The producer validates test
outputs; the replay job independently verifies the three native bundles.
Report consistency alone cannot authenticate the producer. Missing,
cancelled, failed or skipped required jobs block merging. Re-run failed jobs
after a runner outage. There is no macOS waiver or cross-run shortcut.
Dependency caches are still reusable. Release promotion requires a fresh
successful main build and corresponding main backend evidence.

For a fork, the first run stops before executing project code. A maintainer
with write access must inspect the proposed revision, including workflow
changes and native helpers, then **Re-run all jobs** on that run. Repeat on
new revisions. Use only GitHub-hosted runners for PRs. No release credentials,
personal hardware or external account are needed for this path.

Timed soak measurements are manual diagnostics only. CI, releases and dry runs
do not run them. Protected replay and approval requirements still apply.

### Software Vulkan replay

See [RenderDoc capture and replay](renderdoc/README.md) for import limits,
cache behavior and worker isolation.

On trusted Linux x86-64, install CMake, Ninja, a C++20 compiler, Vulkan
headers, Vulkan tools, Mesa Lavapipe and Bubblewrap with private namespaces.
See [the hosted setup](../.github/actions/software-replay/action.yml) for Ubuntu packages.

```sh
python3 -m dev.verification provision slang renderdoc
xvfb-run -a python3 -m dev.verification run --check software
```

This check creates one pair of captures for `software-ide`, `benchmark` and
`stability`. To run one consumer, use `run software-ide` or `run stability`.
`run software` creates and validates the frames alone.
Set `SLANG_LVP_ICD` to the Lavapipe JSON if multiple ICDs match. The suite
requires one CPU device and checks both capture logs against that device.
It compares resource identities by their relationships within a frame because
RenderDoc assigns fresh resource numbers. Events, views, hashes and bindings
still have to match. `software-ide` also requires Git and the Gradle JDK,
recreates both frames, checks the compute record after dispatch and runs
`renderDocTest` with a fresh XML report. This is software execution evidence.

### Large shader workspaces

Run `python3 -B dev/renderdoc/test_ranges.py` for nested SPIR-V buffer range tests. The
[Linux observer checks](renderdoc/observer/README.md) exercise in-memory shader changes,
submission timing and launch-local layer ordering. For the packaged path, pass
`-PvulkanObserverDir=build/observer` to `renderDocTest`, set `SLANG_RENDERDOC_VKCUBE`
to the installed executable and leave `SLANG_VULKAN_OBSERVER` unset.

Linux replay preflight and IDE workers both launch through `replay-linux.sh`. Run
`renderDocTest` directly. Wrapping Gradle in a separate clean RenderDoc profile can hide
isolation regressions. Verify the hashes of the desktop profile before and after replay.
`ReplaySessionTest` checks the private mount, cache reuse, driver invalidation and crash
budget. Test on machines with Bubblewrap and with only util-linux. The worker needs mount
namespaces and GPU access. It retains filesystem access to captures: only use trusted inputs.

### Windows replay

Use a clean Windows VM to test MSI discovery, standard-user permissions, non-ASCII paths,
missing tools, and `.\gradlew.bat gpuTest`. For driver validation, use a physical Windows
host or a VM with a passed-through supported GPU and vendor drivers. Check the adapter
inside the guest. A virtual display adapter alone cannot validate the vendor replay path.

Install RenderDoc and use the project's Gradle JDK. Capture small, trusted frames on the
machine being tested. Include draws with shader reflection in each frame and a graphics
pipeline with a root signature in the D3D12 frame. Put `Vulkan.rdc`, `D3D11.rdc` and
`D3D12.rdc` in one directory, then run in PowerShell:

```powershell
$env:SLANG_RENDERDOC_WINDOWS_FRAMES = (Resolve-Path ".\frames").Path
.\gradlew.bat windowsReplayTest --no-daemon
```

The task requires all three APIs, reopens each capture in a fresh worker and inspects
the D3D12 root signature. Keep `build/test-results/windowsReplayTest/` with the GPU,
driver and RenderDoc versions. Repeat with a cold IDE cache and after a driver update.
Use Process Monitor filtered to the worker PID to check writes to the roaming RenderDoc
directory. Windows uses a known-folder API; setting `APPDATA` alone does not establish
native profile isolation. Linux mount isolation does not apply to Windows.

Run `SLANG_GPU_WORKSPACE=100000 ./gradlew benchmarkGpu --tests '*CaptureBenchmarkTest.indexedWorkspace'`
to create an isolated project with 100,000 unrelated shaders and one captured source. Other supported
counts are 1000, 10000 and 50000. The test reports the first selection (including any remaining IDE
indexing), warm median and p99. It asserts a single source extraction across 102 selections. This
measures the capture inventory only. To exercise compilation in `renderDocTest`, set
`SLANG_PREVIEW_COMPILER` to the absolute path of `slangc`.

## Releasing the plugin

Merging a PR only starts validation. Keep `trusted-replay` and `release` restricted to `main`,
require owner approval for `release`, and block updates and deletion of `v*` tags.

1. Update `version` in `build.gradle.kts` via PR. After review and merge, update local `main`
   and wait for `candidate` and **Validate shader backends** to pass on the same SHA.
   If evidence expired, run **Verify changes** and **Validate shader backends**
   on `main`. The release planner checks the three native archives and replay job.
   Release testing uses **Release → Run workflow** on `main`, the exact tag and
   `publish` left **off**. This checks the ZIP and trusted replay without creating
   a tag, draft or Marketplace submission. The IDE launcher below requests publication.

   **Replay policy:** keep `trusted-replay` restricted to `main`. The default
   still checks the protected report. After confirming the software job in
   **Performance and stability** passes on hosted Linux, a maintainer can set
   the repository variable `SOFTWARE_REPLAY=enabled` to repeat that job inside
   `trusted-replay` on every release. It requires both release tests and the
   current SHA. This mode needs no contributor GPU or manual evidence. A
   dedicated `GPU_RUNNER=enabled` takes precedence. A failing provider never
   switches to another one automatically.
2. Select **Release New Version** in IntelliJ and press Run. The equivalent command is
   `./gradlew releaseNewVersion -Pmarketplace=true`. Omit the property for GitHub only.
   The launcher rejects an existing tag, draft, release or listed Marketplace version before
   starting replay. In the default report mode it uses a temporary checkout of the exact `main` commit so local edits
   are excluded. It reuses a current trusted report for this commit when available.
   Otherwise it captures both frames, tests them and writes a test summary to
   `trusted-replay`'s `REPLAY_REPORT` variable, then dispatches the workflow.
   The workflow trusts the environment's administrators to record genuine results. Release
   checks fail if the report is missing, older than seven days or for another commit.
   For automatic hardware runs, set the **repository** variable `GPU_RUNNER=enabled` only
   after provisioning an isolated, ephemeral Linux runner labeled `gpu` restricted to trusted
   workflows. Never register a personal workstation as a runner for public PRs.
3. For manual dispatch in report mode, first record replay with
   `python3 dev/renderdoc/release.py` in a clean checkout. For all modes
   select **Actions → Release → Run workflow**, `main`, the
   exact `release_tag` (e.g. `v0.1.3`), and optionally `marketplace`. Enable `publish`
   only for a real release. Do not pre-create a tag.
   For Marketplace submission, configure a [Marketplace token](https://plugins.jetbrains.com/author/me/tokens)
   with access to plugin 34360 and run `gh secret set MARKETPLACE_TOKEN --env release`.
   Enter the token at the hidden prompt. GitHub-only releases need no Marketplace token.
4. Review the candidate results and SHA-256 in the job summary before approving the
   `release` deployment. The job checks the producer repository, run, revision, ZIP
   digest against the preapproval value, embedded plugin ID, version and current main SHA. It creates a new
   protected tag and GitHub draft with generated notes, the verifier's ZIP and a SHA-256 file.
   If selected, Marketplace receives that same ZIP before GitHub publication. JetBrains
   reviews submissions independently. For manual Marketplace uploads use the release ZIP.

If publication stops after tag creation, inspect the tag SHA, draft, checksum and Marketplace
submission history before completing the draft manually. Never move a tag or blindly retry
an upload after a timeout. Use a new version for a different build.
