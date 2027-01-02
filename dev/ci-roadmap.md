# Portable verification: implementation and handoff

Resume here after a session change. Work on `revised-shader-analysis`. The
starting commit is `d92699e`; the working tree already contains the Wave 11
changes, including recipe 3. Preserve them. Implement sequentially with one
owner. Update this page after each tested increment. No push, publication,
branch protection change or paid service is part of this migration by default.

## Contract

Any contributor can inspect and run the same checks from a clean checkout.
Python coordinates; Gradle owns Kotlin, IDE tests and packaging. Use existing
backend probes and decoders. No personal paths, mandatory GPU, cloud login,
developer machine, paid runner or manually maintained evidence for normal CI.
No permanent server. Never run code from evidence bundles. Do not expose
credentials, privileged jobs or personal runners to PR code. Keep `candidate`
as the required status on main and preserve the protected release environment.
Keep existing release checks until a tested replacement covers the same claims.

## Milestones in dependency order

| Stage | Phase | Implementation and exit criterion |
|---|---|---|
| A | 0. Inventory | Map jobs, public tasks, triggers, dependencies, artifacts and release gates. Record observed costs and failure causes. |
| A | 1. Engine | `python -m dev.verification doctor/list/plan/run/report/replay`. Typed suites, deterministic graph checks, local execution, timeouts, cancellation, bounded concurrency, explicit reasons and machine-readable reports. |
| A | 2. Evidence | Share one data-only verifier. Reject contradictory statuses, mismatched inputs, controls and readbacks, even after rehashing. Preserve legacy replay and flag missing proof. Follow [audit](verification-guide.md). |
| B | 3. Toolchains | Discover, probe, lock and cache by OS, architecture, ABI, version and digest. Opt-in provisioning only; respect licenses. Test clean Linux, Windows and macOS. |
| B | 4. Suites | Register core, integration, backend, runtime, performance and release checks. Each declares capabilities, inputs, outputs, limits and policy. Retain Gradle and backend implementations. |
| B | 5. Providers | Same plan locally and on standard public GitHub runners. No external accounts or paid services. |
| C | 6. NVIDIA | Compile the multi-record fixture and check layout, PTX assembly and negative controls on Linux. |
| C | 7. Native | Windows WARP and SDKs, Metal and device classification, Linux Vulkan/WebGPU/CPU. Prove software Vulkan capture and RenderDoc replay on hosted Linux. Separate archived, software and hardware results. |
| D | 8. Workflows | Four entry points: Verify changes, Validate shader backends, Performance and stability, Release. Move shared setup into actions. Run in parallel with existing gates before cutover. |
| D | 9. Reporting | Local Markdown, JSON and HTML plus Actions summary: first failure, reproduction, provenance, coverage, skipped/inconclusive and fresh/replayed results. |
| D | 10. Selection | Dependency closure, explain selections, invalidate on fixture/tool changes. Observe against full runs before skipping anything. Unknown changes select full coverage. |
| E | 11. Release | Promote the exact verified ZIP from trusted main, check its digest and provenance, mandatory coverage, protected approval, optional Marketplace submission. Dry run only. |
| E | 12. Audit | Compare old/new tests at identical revisions, clean environments, fork PRs, broken tools, stale caches, corruption, cancellation, missing runners, performance and release dry run. Retire old code only after parity. |
| F | 13. Consolidate | One catalog, explicit coverage policy, shared local/hosted commands, dependency outputs and one candidate report. Preserve protected publication. |
| G | 14. Target contracts | Require frontend coverage of every recognized output, independent validation of every selectable target and evidence for every applicable platform. |

## Baseline and safeguards

* `build.yml`: main, PR, merge group, scheduled and manual. `dev/ci_plan.py`
  reuses exact Git trees, including partial macOS waivers. `candidate` checks
  jobs **and** artifacts. `publish` requires manual main, release environment
  and a validated main distribution. Renaming this file also affects the
  planner, release scripts, workflow tests and branch policies.
* `qodana_code_quality.yml`: reusable, manual and `testing-pipeline` push.
  Keep SARIF and annotation behavior and audit permissions for forks.
* `target-validation.yml`: currently on the development branch. Harness on
  matching PRs, native collection only for allowed trusted events, then
  cross-platform replay. Check dispatch and schedule after landing on main.
* The pre-migration sample of 100 runs (Dec 3–30, 2026) had 12 successful,
  30 failed and 9 cancelled builds, 5 successful and 4 failed target runs,
  39 successful and 1 failed Qodana run. Successful elapsed medians: 14.7,
  13.7 and 7.0 minutes respectively. Historical sample, not current failure
  probabilities. Runs 51551292369 and 51515461244 had cancelled macOS jobs
  with zero steps. Run 52286414283 failed the maintainer replay check.
  Measure cold/warm dependency costs separately before changing caches.
* See [GPU test selection and release requirements](validation.md),
  [target coverage](target-validation.md) and [verification audit](verification-guide.md).

## Resume checkpoint

Resume at [Stage G](#stage-g--target-contracts). Earlier sections record the
checks at each milestone. Use the current [contributor commands](validation.md#contributor-verification).

### Stage A — first tested increment

* `python3 -B -m dev.verification list --json` inventories 23 local suites and
  all 13 jobs in the three workflows. `doctor` discovers tools, `plan` orders
  prerequisites, `run` serializes shared outputs, `report` reads the latest
  JSON, and `replay` verifies unpacked bundles offline. No automatic installs.
* `python3 -B -m dev.verification run engine harness metrics ranges workflow`
  passed on Linux: 106 unittest cases including one skip, plus the existing
  candidate/publication simulation. Default suites also passed with nine
  optional skips in a Linux copy containing only `dev`, workflow files and
  RenderDoc resources, an empty HOME and no project SDK. This is a smoke test;
  clean Windows/macOS checkouts and hosted execution remain untested.
* Shared `dev/targets/replay.py` now checks CUDA controls, aggregate status,
  PTX producer, exit code and legacy readback. Both verifiers rejected all
  four original audit mutations on a fresh 197-file Linux recipe 3 collection.
  `--extended --ci` passed with Slang 2026.22, wgpu 0.33.0 and CUDA wheels
  12.9.86. Driver unavailable (77), NVCC absent. Replayed and checked all 569
  files in the three recipe 2 bundles from run 52845225361. No new hosted run.

### Stage B — portability

* Stage B had 33 suites. See [toolchain setup](validation.md#managed-toolchains).
  `provision` manages
  Slang, DXC, vcpkg, SPIR-V Tools, glslang, NVRTC, ptxas and WebGPU. No system
  installs. JDK, LLVM/Clang, RenderDoc, Naga, Tint and platform SDKs remain
  external. Linux wheel locks cover x86-64 CPython 3.12–3.14. Confirmed 3.12
  wheel selection and hashes and ran 3.14 locally.
* Pinned glslang and SPIR-V Tools cold build with four workers: 6.9 min
  (vcpkg report). Warm integrity check: 0.257 s on this Linux host. Both
  are observations, not performance guarantees. Cache keys and locations
  are derived by `toolchains.py`; caches are private and never evidence.
* Passed all five focused backend suites, reflection, specialized, native and
  extended collection locally. The 219-file Linux recipe 3 bundle and the 569
  archived files replayed. Repeated reflection, specialized, extended, HLSL
  and CUDA checks with an empty HOME, copied project inputs, system tools and
  the managed cache, without a project SDK or personal environment variables.
* Target validation now invokes the shared harness, uploads logs and caches
  hash-pinned Linux wheels. Simulated Actions PR environment: 116 tests passed,
  one skipped. Actionlint and candidate/publication gate simulation passed.
  Actual hosted Windows, macOS, fork and Linux runs still need verification.

### Stage C — native verification

* Linux compilation, negative assembly control and reflection passed. PTX
  contains two barriers, an atomic add, half conversion and a 48-byte stride.
  Stage G retains this fixture and removes the device execution path.
* Rechecked 569 archived files for Linux, Windows and macOS plus 219 fresh
  Linux files. Distinguish WARP, Apple Paravirtual, Mesa CPU and vendor GPU
  execution. No new physical driver or hosted evidence was collected.
* Separate graphics and compute descriptor sets avoid a Lavapipe crash with
  inline uniforms. Compare traces modulo capture-local IDs, retaining
  aliases, events and source hashes. Use the freshly exported trace with
  the matching IDE fixture. Software replay cannot certify vendor hardware.
  Checked both frames and the compute bytes on Mesa 25.0.7 and 26.3.3.
  The managed RenderDoc 1.47 archive requires XCB. Mount its embedded Python
  library read-only in the worker namespace to keep the verified cache
  reusable. IntelliJ replay on Mesa 26.3.3: 28 passed, including both
  required release tests; 8 optional launch, compiler or Windows cases skipped.

### Stage D — workflows and reporting (initial migration)

* Four workflows and 14 jobs. `build.yml` retains `candidate`, Qodana,
  verifier and integration artifacts. The standalone Qodana workflow's
  `testing-pipeline` trigger is retired; dispatch Verify changes to run it.
  Shared actions bootstrap vcpkg and software Vulkan. Backend jobs retain
  the existing trusted development push and add main. PRs run harness tests
  only in that workflow. Exact-tree reuse and macOS waivers are confined
  to the PR/merge path. Main, scheduled and manual builds are fresh.
* The 37-suite catalog, Markdown, HTML, JSON, first problem, reproduction,
  environment and run-specific diagnostics live in `dev/verification`.
  `plan --base` is observation only. Unknown paths select all suites.
  PRs still run the normal gates and weekly verification runs the full
  candidate; hosted selection accuracy is unmeasured. Keep skipping disabled.
* A copied Linux checkout with empty HOME, no local SDK and a simulated
  fork-like PR environment ran 122 Python tests (9 skipped) plus the
  workflow simulation. Fast checks, `benchmarkGpu` and medium stability
  passed. Stability: scale 6, stress 7, fault 26, soak 1. This short run
  does not establish extreme endurance or external engine compatibility.
* Simulated main dispatch in the development checkout: 122 Python tests
  (one skipped), workflow gates and `software-ide` passed. The managed
  RenderDoc cache verified again after the run. `actionlint`, composite
  YAML parsing, Bash syntax and whitespace checks passed. IDE Slang
  diagnostics were clean; the IDE bridge did not expose `get_file_problems`
  for the Kotlin trace test. Gradle compiled and ran that test.

### Stage E — promotion and audit

* `release.yml` requires manual main dispatch and defaults to dry run.
  Both planning and publication verify the same successful main producer's
  ZIP, repository, run, SHA, descriptor and checksum. Publication additionally
  compares with the digest shown before approval. Native backend evidence
  must include all three unexpired archives and a successful replay job.
  Protected `release` and `trusted-replay` environments remain required.
  See [release policy](validation.md#releasing-the-plugin).
* The default replay policy remains unchanged. After hosted software parity,
  `SOFTWARE_REPLAY=enabled` selects the standard Linux runner; no automatic
  fallback on failure. No repository variables or rulesets were changed.
* Local dry run preserved every byte of a pre-existing 0.1.3 distribution
  (SHA-256 `ffa1f9e582ce8a05282310b46861239af93979b08fe3bfffe34366934d5f2322`).
  This used simulated producer metadata and cannot authorize publication.
  Gate simulations reject changed main, skipped/missing jobs, partial,
  expired or fork artifacts, changed provenance and a replacement ZIP with a
  refreshed digest after preflight. No draft, tag or upload was created.
* **Hosted cutover pending.** Compare old and proposed jobs on identical
  revisions before merging. Confirm real fork token permissions, Qodana
  annotations, runner queues, cold/warm caches, Xvfb and private mounts,
  Windows/macOS SDKs, backend evidence, candidate and a main dry run with
  publish off. No push or dispatch was authorized. Keep the prior revision
  available for rollback. The local GitHub simulation cannot establish
  protection configuration or runner parity.

### Pre-merge enforcement update

* Supersedes Stage D's PR reuse and waiver policy. GitHub's active
  `Protect main` ruleset requires a PR, an up-to-date branch and `candidate`
  with no bypass actors. Keep that status name. Every PR and merge group
  now calls the backend and performance workflows in the same run. No
  cross-run substitution or `skip-macos` waiver. Review fork revisions
  before a maintainer re-runs all jobs. See [candidate checks](validation.md#candidate-checks).
* [Run 53180546123](https://github.com/machinemaslo/slang-jetbrains-extension/actions/runs/53180546123)
  at `9e66fb2` predates this enforcement change. All three native jobs passed.
  Offline verification of 196 Linux, 221 Windows and 173 macOS files passed
  the new readback requirements, including D3D11/12 WARP and both Metal
  libraries. The Metal device is paravirtual.
* Simulated hosted PR on Linux: `run stability` produced fresh Lavapipe
  frames, passed IntelliJ replay and ran all six medium suites (42 passed,
  no failures or skips). No pre-existing capture needed. No claim of
  physical GPU, third-party capture or eight-hour soak coverage.
* Verify the new gate on an actual PR after pushing this follow-up. Check
  the hosted software job, fork approval and status aggregation in particular.
  The four workflow files contain 16 jobs including the two reusable calls.

### Stage F — architectural consolidation

* [Catalog](verification/catalog.py): suite commands, capabilities, dependencies,
  outputs and required JUnit reports. [Policy](verification/policy.py):
  candidate checks, platforms and packages. `list --json` exposes both.
  Add a suite to the catalog and to the appropriate check. Only changes
  requiring new infrastructure or artifact transport need workflow edits.
* `plan --check NAME` and `run --check NAME` use the same dependency closure.
  GitHub schedules jobs, provisions tools and transports evidence. The Python
  engine runs each dependency once per invocation. `software` feeds both
  `software-ide` and `stability`. Native and cross-platform checks live in
  [fixtures.py](verification/fixtures.py); existing validators own the formats.
* [Gate](verification/gate.py): require the current repository, revision,
  workflow run, OS, full planned suite results and nonempty artifacts. A
  failed job always blocks, even with a passing report. `plan` and Qodana
  use Actions results directly. Release still requires exact-main promotion,
  protected replay and approval. See [reproduction instructions](validation.md#candidate-checks).
* Local checks: fresh Mesa capture shared by IntelliJ replay and all six
  medium suites, 219-file extended Linux collection, and Kotlin replay of
  all 590 files from the successful `9e66fb2` native run. Gate tests mutate
  job results, artifact inventories, identities, suite results and JUnit
  evidence. An actual hosted PR, fork approval and protected release dry
  run remain pending. No new branch protection settings are required.
* Stage F checkpoint: 39 suites and 14 pre-merge checks. The local Linux
  plugin run recorded 923 passes and 14 skips, then all four MCP tests
  passed. The playground fixture refreshes externally generated files
  before lookup. An intermittent navigation assertion passed in isolation
  and on subsequent full runs; its cause remains unconfirmed.
* A simulated PR produced separate capture and IDE reports from one Mesa
  run. IntelliJ replay passed 28 cases with eight skips. All 42 medium
  stability cases passed across six suites. The gate accepted the software
  report. The CLI now rejects overlapping runs to protect Gradle outputs.
  Verification tests (29), target harness (90 passed, one skipped),
  workflow simulations and actionlint passed. Physical devices, the extreme
  tier and extended soak remain separate from this local evidence.

### Stage G — target contracts

* [Coverage inventory](verification/coverage.py): 33 frontend requests on
  each platform, four exact diagnostic controls, and native owners for all
  16 native output fixtures. [Evidence guide](verification-guide.md) explains
  which product features each check protects. The candidate gate rejects
  missing phases, tests without a passing owner and incomplete metrics.
* The 12 pre-merge checks share the Linux backend environment for Python,
  native compilation and installed IntelliJ validators. The software job
  shares two fresh Mesa captures between replay, benchmarks and stability.
  Releases require trusted artifact verification, protected replay and approval.
  Timed soaks are excluded from automation.
* Pinned NVCC, CCCL, NVRTC and ptxas run on a CPU. Removed the external
  session and device execution paths. Legacy bundle verification remains
  data-only. The strict IDE tests use the DXC assembler API on Linux.
* Local checkpoint on the working tree based on `9e66fb2`: all 90 target
  harness cases ran without skips. Linux extended collection, SDK, reflection,
  specialized probes and strict IDE output tests passed. Cross-platform replay
  passed using fresh Linux evidence and historical Windows/macOS fixtures.
  Historical Linux evidence lacks NVCC and fails current coverage.
* An interrupted plugin run coincided with system memory pressure. Subsequent
  local Gradle runs use a separate memory-limited scope. The newly enabled
  preview cases exposed missing libffi6 and Slang library search paths in
  the embedded worker. Hosted PR, fork approval, fresh native Windows/macOS,
  Qodana and a protected release dry run still require hosted verification.
* Both live-preview regressions passed with the private libffi6 dependency
  and the Slang library directory on the worker's search path. All 12
  benchmarks and 42 medium cases passed. The manual Vulkan launch timed out
  during that run; the fixture now leaves process termination to its handler.
* Naga 30.0.2 accepted the generated WGSL fixture and rejected an undefined
  function with a source location. Cargo registry access failed locally, so
  the local build used the packaged lockfile and checksum-verified crates
  from static.crates.io. Both branches of the guarded CUDA fixture compiled
  and passed their negative controls. All 617 files in the mixed-platform
  replay set passed independent verification.
* Linux verification after isolating the test processes: 929 plugin tests
  passed, 12 exclusions assigned to platform or integration suites, and
  all four MCP tests passed. IntelliJ inspection of the five changed Kotlin
  tests reported no issues. The Gradle file retains an existing weak warning
  on the XML parser feature identifier for rejecting document type declarations.
* `fixtures-x64-linux` passed all nine suites with 34 engine, 90 harness,
  three metric, seven range, seven SDK, seven reflection and two installed
  toolchain tests. The IDE now checks 11 Linux recipes, including WGSL through
  Naga. Windows requires native DXIL and DXBC success and macOS requires
  Xcode validation of Metal source and library output.
* `software` passed with 35 IntelliJ replay cases, 12 benchmarks and 42
  medium cases, zero skips. The short soak recorded 20 replacements. Fast
  checks, public task selection, workflow simulations, actionlint and Kotlin
  replay against the updated Linux bundle passed.
* Plugin Verifier passed for IU-262.8665.258. Rechecked software evidence
  with digest matching across the capture pair, IntelliJ replay, benchmarks
  and engine metrics.
* Latest checkpoint: removed the endurance job from releases and dry runs,
  and removed the timed soak from the default runner and CI. The five
  remaining stability suites passed 41 tests with no skips on fresh Mesa
  captures. The standalone soak requires an explicit manual invocation.
