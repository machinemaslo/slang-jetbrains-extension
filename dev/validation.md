# GPU test selection and CI

Run `python3 dev/check_tasks.py` from the repository root on Linux to check the six public
task graphs independently. Gradle writes JUnit XML to `build/test-results/<task>/` and HTML
to `build/reports/tests/<task>/`. Archive `test` results before invoking `test` again with a filter.

| Test task | JUnit selection | Additional inputs |
|---|---|---|
| `fastTest` | `fast` | Kotlin sources, bundles, test resources and playground fixtures |
| `gpuTest` | `gpu & (fast \| platform)` | IDE test sandbox and worker helpers |
| `test` | All except `renderdoc` and `benchmark`, including untagged tests | Native installation, manifest and compiler, language server and formatting fixtures |
| `renderDocTest` | `renderdoc` | [Prepared captures, bindings and replay](playground/README.md); both basic and extended cases must pass |
| `benchmarkGpu` | `gpu & benchmark` | Sets `SLANG_GPU_BENCH=1` and `SLANG_GPU_SCALE=1`; optional `SLANG_GPU_SOURCE`, capture fixtures and `SLANG_GRAPH_PROFILE=1` |

Use one cost tag per test. `gpu` selects the feature independently. For a class with mixed costs,
put only `gpu` on the class and cost tags on individual methods. Live replay and benchmarks run
fresh even when the configuration cache is warm.

For the migration check on Linux with OpenJDK 27 and IDEA `262.8665.258`, a small Kotlin test
edit took 1.9 s for `fastCheck` and 14.9 s for the subsequent `gpuTest` (wall time, one run
each, warm configuration cache). `VCPKG_ROOT` was unset and the native tools and RenderDoc
were excluded from `PATH`. These measurements are local observations, not CI thresholds.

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
  Their measurements moved to `CaptureBenchmarkTest.runtimeLookup` and `realGraph`. The latter
  owns the temporary directory formerly passed to `extendedGraphKeepsStorageAndCopyEvidenceConservative`.
- Linux runs fake worker and session tests, including the unsupported capture preflight. macOS
  checks unavailable replay. `SLANG_RENDERDOC_VKCUBE` enables the optional Linux launch case;
  `SLANG_RENDERDOC_WINDOWS_FRAMES` selects the optional native Windows Vulkan and D3D cases.
- Linux runs `SLANG_REFLECTION_CONTRACT_TESTS=1` and a separate `test -PmcpSmokeTest=true`.
  Windows runs `SLANG_MSBUILD_FIXTURE_TESTS=1` with `--tests '*MsBuildReflectionTest'`.
  `SLANG_PACKING_BENCH`, `SLANG_PACKING_EXHAUSTIVE` and `SLANG_REFLECTION_BENCHMARK` remain
  ordinary suite selectors.

## Regression checks

- `ResourceGraphTest` extracts the framebuffer, descriptor binding and producer pipeline
  from separate files. Cross-file inference is limited to sibling files in one content root
  with an unambiguous framebuffer setup and pipeline namespace. It checks deletion,
  restoration, conflicting bindings and a second directory.
- `ResourceNavigationTest` checks cached navigation during indexing and a fresh snapshot after
  returning to smart mode. The playground adds C++ and the trace separately. Only the trace
  establishes verified navigation in that fixture.
- `ShaderResolutionTest` checks that static and reflected endpoints agree on addresses and
  reject conflicting declarations.
- `CaptureWorkspaceTest` uses both Vulkan captures. An unrelated shader leaves the snapshot
  available. Editing Fill temporarily hides only the extended frame. A competing copy of
  Resolve invalidates navigation in both directions until source identity is unambiguous.

## Candidate checks

Run `python3 dev/check_workflow.py` with Bash, jq and PyYAML to exercise the gate scripts
against missing, skipped, failed and cancelled jobs, stale artifacts, invalid drafts and mismatched tags.

The build workflow calls Qodana for the same SHA and requires its result alongside fast checks,
the OS matrix and the strict verifier. The candidate job also checks GitHub's artifact inventory
for this run, including each OS report and package, both integration reports and the verifier
report for the candidate SHA. PRs retain the full OS matrix and verifier. Before changing
required checks, verify the `candidate` status on a PR and a merge group, including a failed job.
Keep mergeable heads up to date if the repository has no merge queue.

Configure protected `trusted-replay` and `release` environments restricted to `main`, and restrict
the dedicated Linux GPU runner to this trusted workflow. Require release approval and protect
release tags against movement. Scheduled runs require benchmark and replay reports.

To publish a GitHub release, create its tag on the current `main` commit and prepare a draft
with that tag. In **Build and verify → Run workflow**, select `main` and enter the tag in
`publish_draft`. Leave it blank for an ordinary validation run. Publication requires all three OS
jobs, fast checks, Qodana, verification, trusted hardware replay and a tag pointing to the tested
SHA. The publish job alone has write access to contents. Direct manual publication outside this
workflow bypasses the gate; restrict repository release permissions accordingly.
