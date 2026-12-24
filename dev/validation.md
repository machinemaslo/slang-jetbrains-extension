# GPU test selection and CI

Run `python3 dev/check_tasks.py` from the repository root on Linux to check the six public
task graphs independently. Gradle writes JUnit XML to `build/test-results/<task>/` and HTML
to `build/reports/tests/<task>/`. Archive `test` results before invoking `test` again with a filter.

All five plugin test tasks also check worker stderr. An uncaught JVM thread exception or
an IntelliJ `ERROR: Unhandled exception in …` / `ERROR: Uncaught exception in …` report
fails the Gradle task even when JUnit reports every test passed. Search the task log for
`Uncaught background exceptions` and the named thread. Handled warnings, including the
malformed YAML fixture, remain visible without failing the task.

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
against missing, skipped, failed and cancelled jobs, stale artifacts, invalid replay reports and mismatched tags.

`candidate` requires fast checks, Qodana, the OS matrix and Plugin Verifier. It checks each
new job's reports and packages, then saves the verified ZIP as `validated-<Git tree ID>`.
`plan` looks for an unexpired artifact from a successful run of this workflow in the same
repository. It compares all tracked files, including workflow and build changes. Identical
trees can reuse results across PRs, merge groups and `main` even when commit IDs differ.
Fork artifacts are excluded. Missing or expired evidence requires validation again.
Scheduled benchmarks and replay checks remain periodic.

When GitHub cannot allocate a macOS runner, a maintainer can apply `skip-macos` to one PR
(`gh pr edit NUMBER --add-label skip-macos`). Adding or removing a label starts a new run.
The waiver persists on subsequent commits to that PR until removed. Use it only for runner
outages. A waived PR produces `validated-no-macos-<tree>`. If the files match, `main` runs
only the missing macOS job. A release always requires a fully validated `main` distribution.

## Releasing the plugin

Merging a PR only starts validation. Keep `trusted-replay` and `release` restricted to `main`,
require owner approval for `release`, and block updates and deletion of `v*` tags.

1. Update `version` in `build.gradle.kts` via PR. After review and merge, update local `main`
   and wait for `candidate` to pass. Use a trusted Linux GPU machine with the playground
   dependencies and authenticated GitHub CLI. If the artifact expired, run **Build and verify**
   on `main` with a blank tag to restore it.
2. Select **Release New Version** in IntelliJ and press Run. The equivalent command is
   `./gradlew releaseNewVersion -Pmarketplace=true`. Omit the property for GitHub only.
   The launcher rejects an existing tag, draft, release or listed Marketplace version before
   starting replay. It uses a temporary checkout of the exact `main` commit so local edits
   are excluded. It reuses a current trusted report for this commit when available.
   Otherwise it captures both frames, tests them and writes a test summary to
   `trusted-replay`'s `REPLAY_REPORT` variable, then dispatches the workflow.
   The workflow trusts the environment's administrators to record genuine results. Scheduled
   checks and releases fail if the report is missing, older than seven days or for another commit.
   For automatic hardware runs, set the **repository** variable `GPU_RUNNER=enabled` only
   after provisioning an isolated, ephemeral Linux runner labeled `gpu` restricted to trusted
   workflows. Never register a personal workstation as a runner for public PRs.
3. For manual dispatch instead, record replay with `python3 dev/renderdoc/release.py` in a
   clean checkout, then select **Actions → Build and verify → Run workflow**, `main`, the
   exact `release_tag` (e.g. `v0.1.3`), and optionally `marketplace`. Do not pre-create a tag.
   For Marketplace submission, configure a [Marketplace token](https://plugins.jetbrains.com/author/me/tokens)
   with access to plugin 34360 and run `gh secret set MARKETPLACE_TOKEN --env release`.
   Enter the token at the hidden prompt. GitHub-only releases need no Marketplace token.
4. Review the candidate results and approve the `release` deployment. The job checks the
   verified ZIP's embedded plugin ID and version and the current main SHA. It creates a new
   protected tag and GitHub draft with generated notes, the verifier's ZIP and a SHA-256 file.
   If selected, Marketplace receives that same ZIP before GitHub publication. JetBrains
   reviews submissions independently. For manual Marketplace uploads use the release ZIP.

If publication stops after tag creation, inspect the tag SHA, draft, checksum and Marketplace
submission history before completing the draft manually. Never move a tag or blindly retry
an upload after a timeout. Use a new version for a different build.
