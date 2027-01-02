# Isolated SDK worker benchmark

From the repository root on Linux x86-64, with Python 3, `clang++`, `prlimit`
and the local vcpkg Slang SDK installed:

```sh
python3 -B -m dev.targets.sdk_benchmark
python3 -B -m unittest -v dev.targets.test_sdk_recovery dev.targets.test_sdk_worker
```

Both commands default to `vcpkg_installed/x64-linux/tools/shader-slang/slangc`.
`SLANGC` can select another vcpkg installation with the same directory layout.
The benchmark checks the CLI version against `dev/verification/slang.lock.json`
and the worker checks the loaded SDK against the CLI. Builds use temporary
directories. Only trusted local fixtures are compiled; no shader executes.

## Local measurements

Linux x86-64, Intel Core Ultra X7 358H, Python 3.14.10, Slang 2026.22.
Median wall time per revision, nine samples per cell:

| Outputs | CLI | Fresh SDK worker | Reused SDK worker |
| --- | ---: | ---: | ---: |
| SPIR-V | 157.55 ms | 138.61 ms | 4.77 ms |
| SPIR-V + HLSL | 333.74 ms | 147.58 ms | 6.27 ms |

Maximum sampled resident memory after a reused worker request was 204,072 KiB.
The JSON output includes each timing and resident memory sample. Use `--rounds`
to vary the default three passes through the original, edited and explicit-offset
versions of `fill.comp.slang`. The order of the three methods rotates each time.

Each CLI target gets a separate `slangc` invocation and JSON reflection.
The SDK links once per revision, with both targets sharing that revision's
`ISession` for the pair. The reused process retains `IGlobalSession` after
one untimed warm-up. Every edit gets a fresh `ISession` because modules are
cached by name. The benchmark rejects restarts, fallback and differences in
`Tile` reflection or artifact hashes. Reflection agreement alone cannot verify
explicit offsets; see `dev.targets.sdk_probe` for artifact validation.

Timing includes snapshot writes, process startup where applicable, IPC,
reflection extraction and artifact hashing. Probe compilation, version checks
and explicit SDK worker teardown are outside the timer. The fresh worker
column helps separate reuse from differences in CLI and SDK work. These
small fixture measurements exclude IDE scheduling and project imports.

The recovery test stops a real child, submits an edit and kills the child
before reading its reply. It verifies cleanup, a complete CLI retry and a
new SDK session for the next revision. Recovery is excluded from the timings.
