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
| B | 5. Providers | Same plan locally and on standard public GitHub runners. Optional Colab via official supported access, interactive fallback, no billed fallback, secrets or unattended quota retries. |
| C | 6. NVIDIA | CPU-tested oracle, two records, guards, changed inputs, no-write control, device and PTX identity, raw bytes and independent replay. Separate NVCC and Slang runs. Expand matrix, precision, synchronization and atomics. Hardware pending until observed. |
| C | 7. Native | Windows WARP and SDKs, Metal and device classification, Linux Vulkan/WebGPU/CPU. Prove software Vulkan capture and RenderDoc replay on hosted Linux. Separate archived, software and hardware results. |
| D | 8. Workflows | Four entry points: Verify changes, Validate shader backends, Performance and stability, Release. Move shared setup into actions. Run in parallel with existing gates before cutover. |
| D | 9. Reporting | Local Markdown, JSON and HTML plus Actions summary: first failure, reproduction, provenance, coverage, skipped/inconclusive and fresh/replayed results. |
| D | 10. Selection | Dependency closure, explain selections, invalidate on fixture/tool changes. Observe against full runs before skipping anything. Unknown changes select full coverage. |
| E | 11. Release | Promote the exact verified ZIP from trusted main, check its digest and provenance, mandatory coverage, protected approval, optional Marketplace submission. Dry run only. |
| E | 12. Audit | Compare old/new tests at identical revisions, clean environments, fork PRs, broken tools, stale caches, corruption, cancellation, missing runners, performance and release dry run. Retire old code only after parity. |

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

Stage A, first tested increment. Current workflows are authoritative until
parity is proven. See [contributor commands](validation.md#contributor-verification).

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

* `dev/verification` now has 33 suites. See [toolchain setup](validation.md#optional-toolchains)
  and [Colab usage](validation.md#optional-nvidia-session). `provision` manages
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
* Tested Google CLI 0.8.1 command options, mocked login/usage and a simulated
  existing session. Ran the generated notebook payload locally: exit 77,
  NVIDIA driver unavailable. No Google login or physical GPU observed. The
  adapter only attaches to a contributor-selected session; no allocation,
  auto-retry or deletion. Browser notebook fallback included.

### Stage C — native verification

* `runtime.cuda` and `runtime.nvcc` use separate freshly built PTX with a
  32-byte global parameter block. Guarded recipe 4 checks two records,
  changed inputs, no-write control, reflection, launch, producer, device,
  driver, hashes and 608-byte observations. `replay-cuda` reads data only.
  CPU tests flip every byte of each case and check swapped records, wrong
  stride, truncation and mutated identities. Target recipes 1–3 remain
  separate. Never promote their single-record CUDA results to guarded proof.
* Linux compilation, negative assembly control and reflection passed. PTX
  contains two barriers, an atomic add, half conversion and a 48-byte stride.
  The generated browser payload returned unavailable (driver exit 77) and
  the independent reader agreed. NVCC and real GPU runs remain outstanding.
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

### Stage D — workflows and reporting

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
