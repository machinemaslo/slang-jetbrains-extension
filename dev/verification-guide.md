# How to verify shader outputs without paying for GPU access

**Update:** Stage A of the [CI migration](ci-roadmap.md) added offline CUDA
consistency checks. Both replay entry points now reject the two false passes
documented below. Legacy CUDA readback is still reported only. Stages B–C
provide a separate guarded byte-level oracle and an [optional Colab notebook
and CLI adapter](validation.md#optional-nvidia-session). Physical execution
is pending. The sections below preserve the original audit and design criteria.

## What we actually verified

The audit used Slang 2026.22, the local Wave 11 changes on top of `d92699e`,
and a separate download of [Actions run 52845225361](https://github.com/machinemaslo/slang-jetbrains-extension/actions/runs/52845225361)
for the committed `d92699e` revision. Keep the two sets of results separate.

| Question | Evidence from this audit | Limit |
|---|---|---|
| Does the IDE check generated files? | Four focused platform tests passed. The strict test required actual tool success for SPIR-V, SPIR-V assembly, GLSL, HLSL, DXIL, DXIL assembly, C++, PTX and LLVM shader IR. The other tests covered manual and discarded outputs, automatic rejection and repair, and missing-tool reporting. | The IDE never executes the program. A successful compilation can still have a skipped check. |
| Does Linux collection test the validators? | Recipe 3 inventoried 220 files with CUDA dispatch requested. NVRTC compiled source and a header consumer, accepted `sizeof(Tile_0) == 48`, and rejected 24. `ptxas` accepted `common/fill.ptx` and rejected the injected invalid instruction. | NVCC was absent. The NVRTC checks use the same compiler library as Slang's PTX path. Assembly does not establish execution. |
| What ran locally? | CPU dispatch matched six floats and preserved a guard. WebGPU on Intel Arc B390 via Vulkan rejected invalid WGSL and returned `[7, 10, 13, 16]` for `sequence.slang`. | The WebGPU shader differs from `fill.comp.slang`. CUDA dispatch was **unavailable**: `libcuda.so.1` missing, helper exit 77. `run.py --extended --ci` still exited zero by design. |
| What ran on hosted machines? | All five jobs passed. Verified recipe 2 inventories for Linux (188), Windows (214), macOS (167), each with the expected Git SHA. Both WARP logs show `2 3 4 5 6 7`. Metal reports `Apple Paravirtual device` and `2 4 5 6 7 -3`. | Software DirectX and paravirtual Metal. The Apple fixture uses different input constants. This run predates the local recipe 3 changes. |
| What does replay test? | `replay.py` checked the three inventories. `kotlin_replay.py` extracted data and `RecordedTargetTest` exercised production artifact decoders, stage matches and mismatches, layouts and metadata. | No native commands run during replay. A recorded PTX version and architecture do not establish CUDA execution. |

### Where each decision happens

* [ShaderCompilation.kt](../src/main/kotlin/slanglsp/build/engine/ShaderCompilation.kt)
  requires a nonempty file. [ArtifactValidation.kt](../src/main/kotlin/slanglsp/build/engine/ArtifactValidation.kt)
  selects the check. [OutputChecks.kt](../src/main/kotlin/slanglsp/build/engine/OutputChecks.kt)
  inspects the exit, expected product and diagnostics. See the [per-format limits](target-validation.md#wave-11-check-generated-outputs).
* [run.py](targets/run.py) collects frontend, emission and validation separately.
  For PTX, inspect `common.json → backendProbes.cuda.checks.ptx`, even when
  `targets.ptx.validation` says `skipped`. [cuda.py](targets/cuda.py) can mark
  aggregate validation passed with one successful check and no failures.
  Inspect each check, its input and `runtime` independently.
* [readback.py](targets/cuda/readback.py) loads PTX through the CUDA driver,
  looks up `main_0` and the 32-byte `SLANG_globalParams`, dispatches one
  thread, synchronizes and checks six floats in a single 48-byte allocation.
  `runtime.input` can be Slang PTX or NVCC PTX. The assembled `cubin` and
  `cuda/cu.ptx` are **not** dispatched. The helper currently prints a line;
  it saves no raw output, guard bytes or device identity.
* [replay.py](targets/replay.py) checks bounded inventory, source identity,
  duplicate reports and selected runtime invariants. `run.py --verify` adds
  recipe checks. [matrix.py](targets/matrix.py) summarizes recorded results.
  A hash can detect changes relative to a manifest. Anyone who controls the
  whole bundle can replace the manifest too.

### Negative controls performed on disposable copies

| Change to a fresh Linux bundle | Original audit results before Stage A | Required behavior |
|---|---|---|
| Replace PTX without updating its digest | Rejected: SHA-256 mismatch | Keep |
| Zero the WebGPU readback and refresh the inventory | Rejected: inconsistent readback | Keep |
| Change CUDA `runtime.status` from `unavailable` to `passed` in both reports and refresh hashes; leave exit 77 and the missing-driver log | **Accepted**, including `check_required()` | Reject contradictory evidence |
| Replace `cuda/ptxas-negative.log` with `unexpected success` and refresh hashes | **Accepted** | Reject missing control diagnostic |

These tests distinguish file integrity from agreement between a claim and its
supporting records. Even perfect agreement cannot authenticate a remote GPU.

## Reproduce the audit today

Run from the repository root. Use an empty private directory, trusted local
compiler and SDK installations, and the [Linux prerequisites](targets/README.md).
The audit used Python with `wgpu==0.33.0`, CUDA 12.9 NVRTC and `ptxas`, plus
SPIR-V Tools, Clang, LLVM, glslang and DXC. The `nvidia-cuda-nvcc-cu12`
wheel supplied `ptxas` here; check `command -v nvcc` separately.

```sh
set -eu
export SLANGC="$PWD/vcpkg_installed/x64-linux/tools/shader-slang/slangc"
export WGSL_SLANGC="$SLANGC"
work="$(mktemp -d)"
python3 -B -m unittest discover -s dev/targets
SLANG_CUDA_RUN=1 python3 -B dev/targets/run.py --extended --ci \
  --slangc "$SLANGC" --output "$work/local"
python3 -B dev/targets/run.py --verify "$work/local"
python3 -I -B dev/targets/replay.py "$work/local" > "$work/report.json"
python3 - "$work/local/common.json" <<'PY'
import json, sys
with open(sys.argv[1]) as stream:
    cuda = json.load(stream)["backendProbes"]["cuda"]
print(json.dumps(cuda["checks"], indent=2))
print("Dispatch:", cuda["runtime"], cuda["commands"].get("dispatch"))
PY
```

`SLANG_CUDA_RUN=1` opts into execution of the freshly built, checked-in fixture.
Omit it to disable dispatch. A missing driver is an expected skip on a CPU
machine. To reproduce the contradictory-status case there, use the same shell:

```sh
python3 -B - "$work/local" <<'PY'
from pathlib import Path
import shutil, sys, tempfile
from dev.targets import evidence, replay, run

with tempfile.TemporaryDirectory() as temp:
    root = shutil.copytree(sys.argv[1], Path(temp) / "copy")
    manifest = evidence.load(root / "manifest.json")
    common = manifest["probes"]["common"]
    cuda = common["backendProbes"]["cuda"]
    assert cuda["commands"]["dispatch"]["exitCode"] == 77
    cuda["runtime"]["status"] = "passed"
    evidence.save(root / "common.json", common)
    manifest["artifacts"] = evidence.inventory(root)
    evidence.save(root / "manifest.json", manifest)
    for verify in (replay.verify, run.verify):
        try:
            verify(root)
        except ValueError as error:
            print(verify.__module__, "rejected:", error)
        else:
            raise AssertionError(f"{verify.__module__} accepted contradictory CUDA status")
PY
```

For the plugin, run the following with the repository JDK and the nine
recipes' tools on `PATH`. Keep the IDE fixture root separate from temporary
tool installations; the plugin deliberately excludes project-local executables.

```sh
mkdir "$work/ide"
JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=$work/ide" SLANG_VERIFY_OUTPUT_TOOLS=1 \
  ./gradlew test --tests '*ShaderCompilationTest.installedToolchain*' \
  --tests '*ShaderCompilationTest.checksEmittedOutput*' \
  --tests '*ShaderValidationTest.automaticChecksReject*' \
  --tests '*ShaderBuildUiTest.missingValidatorKeeps*'
```

For CI replay, use a run from the intended trusted commit while its artifacts
are retained. Confirm the run ID, SHA, job results and each `common.githubSha`.
Use a separate output directory. Never launch a bundled executable or load
downloaded PTX, libraries or shaders into a driver.

```sh
run=52845225361
gh run view "$run" --json headSha,jobs
gh run download "$run" --pattern 'target-validation-*' --dir "$work/ci"
for bundle in "$work"/ci/target-validation-*; do
  python3 -I -B dev/targets/replay.py "$bundle" > /dev/null
done
python3 -B dev/targets/kotlin_replay.py --bundles "$work/ci" --output "$work/replay"
SLANG_TARGET_REPLAY="$work/replay" ./gradlew fastTest --tests '*RecordedTargetTest'
```

## Implementation order

### 1. Make false passes fail offline (no GPU required)

Start in `dev/targets/test_replay.py`, `test_cuda.py` and `test_run.py`.
Turn the four mutations above into permanent tests. Always update both report
copies and the inventory for semantic controls. Require the expected rejection
reason so an unrelated parser failure cannot pass a test.

Add a shared, data-only CUDA consistency check in `replay.py` called from
`_cross_check`. The deeper verifier already calls it via `evidence.verify`.
Use fixed bundle-relative paths and bounded reads. Never resolve a recorded
absolute path on the replay host. Require:

* A passed dispatch has a matching successful command, exit zero, the expected
  log and a checked input. Exit 77 means unavailable. A missing command can
  mean disabled; a crash, timeout, bad result or failed JIT cannot mean passed.
* Match `common/fill.ptx` to the successful Slang PTX assembly check and
  `cuda/nvcc.ptx` to the NVCC path. Preserve which producer was tested.
  A passed `ptxas` control must have the expected invalid instruction before
  any terminator, diagnostic marker, expected failure exit and no negative
  product. Apply the corresponding `#error` check to NVCC.
* Keep recipes 1–3 readable. Reject direct contradictions in available records.
  Label legacy records lacking raw proof **reported only**. Give the stronger
  contract a new recipe version and update `run.py`, `matrix.py` and their tests.
  Keep the manifest schema stable by nesting new records under the probe.

**Done when:** both verifiers reject both false passes, valid unavailable
bundles replay, and the archived Windows, Linux and macOS fixtures still load.

### 2. Collect bytes that establish the layout (no GPU needed to test the oracle)

The [current kernel](playground/renderdoc/fill.comp.slang) writes only `tiles[0]`.
One 48-byte allocation cannot establish the spacing of consecutive elements.
Keep this fixture for compatibility. Add a second trusted shader writing
`tiles[0]` and `tiles[1]` with different exact values, plus a no-write mode.

1. In `cuda/readback.py`, allocate a 256-byte prefix, two 48-byte records and
   a 256-byte suffix. Initialize all 608 bytes to a sentinel. Pass the aligned
   interior pointer and element count two. Read back the **whole allocation**
   after synchronization. Repeat with changed input values and in no-write mode.
2. In a pure Python oracle, use independently specified little-endian floats.
   For each record at `256 + 48*i`, compare `scale` at `+0`, four `tint`
   lanes at `+16,+20,+24,+28`, and `weight` at `+32`. Record padding separately.
   Require intact outer guards and an unchanged allocation for no-write mode.
   A guard detects writes in its range only. Avoid intentional out-of-bounds
   GPU accesses; mutate saved copies for the failure tests.
3. Save per-case raw bytes, inputs, fixture hash, exact loaded PTX digest,
   producer, compiler and driver versions, device name and compute capability,
   launch dimensions, helper revision and exit. Record the allocation and
   comparison rules in the trusted verifier. Do not accept expected offsets or
   values supplied solely by the bundle. Avoid machine identifiers and secrets.
4. Replay must recompute the verdict from the bytes. Test swapped records,
   24-byte stride, one wrong lane, changed guard, stale input, truncated output,
   wrong PTX digest and unchanged output after a required write. A synthetic
   fixture tests the oracle only. Keep synthetic results out of runtime counts.

**Done when:** CPU-only tests exercise all failure modes. Mark physical execution
pending until a real device runs the new fixture.

### 3. Make one free NVIDIA session useful (optional)

Add a CUDA-only collector and a small interactive notebook under `dev/targets/cuda/`.
The existing `--extended --ci` path also requires unrelated CPU and WebGPU
checks. Reuse `cuda.py` and the offline oracle; give the focused bundle its own
explicit entry point and schema so a partial run cannot impersonate full CI.

1. Request a free GPU interactively in [Colab](https://research.google.com/colaboratory/faq.html).
   Before downloads, try `libcuda.so.1`, `cuInit`, device enumeration and a
   context. Record the actual device and driver. If unavailable, print the
   reason and stop. No paid fallback, automatic retries or persistent runners.
2. Fetch a reviewed commit by full SHA and a pinned Linux Slang release with
   its preludes. Verify the archive against a digest pinned independently in
   the reviewed checkout. Check NVRTC, `ptxas`, PTX version and device
   compatibility. The current helper expects CUDA 12 NVRTC and targets at
   least SM 75 for assembly. Report incompatible combinations explicitly.
3. Compile the fixed shaders in a fresh directory. Require the positive and
   negative controls before dispatch. Run Slang PTX first. If NVCC is present,
   run its PTX separately. Record each input and result independently.
4. Run offline verification before export. Download data and logs only, with
   a matching inventory. Recheck locally using the trusted checkout. Keep
   personal paths, access tokens and unrelated notebook files out of the export.

**Done when:** a fresh capture passes both verifiers and fails the mutation
tests. Describe it as one observed device/driver/compiler combination.
An archived capture cannot validate future compiler output or a different GPU.
Free GPU availability is variable. No account or borrowed machine is required
for steps 1 and 2 of this implementation plan.

### 4. Keep CI free and label hardware accurately

Use only [standard public-repository runners](https://docs.github.com/en/billing/concepts/product-billing/github-actions).
Keep the existing trusted-event restriction in [target-validation.yml](../.github/workflows/target-validation.yml).
Run CPU-only verifier tests on pull requests. On trusted runs require each
available compiler control, display skipped runtime checks separately, and
keep uploaded artifacts small with short retention. Never enable paid runners.

For Metal, retain the separate Apple-linked and Slang-produced library checks.
Record device, family support, pipeline entry, library hash and raw guarded
readback for each. For Windows, retain separate D3D11/DXBC and D3D12/DXIL
WARP rows. Apply the same exit/log/input/readback consistency tests to both
platforms. Host CPU architecture, runner label and a successful API call
alone cannot identify physical GPU access. Report software, paravirtual,
device-backed or unknown execution separately. No physical NVIDIA, Apple,
AMD or DirectX hardware result is required for a green CPU-only regression job.
