# Specialized target checks

From the repository root, use a trusted checkout, installed Slang 2026.22
with its preludes, Python 3.10+, Clang with CUDA parsing, and SPIR-V Tools
with `OpSource Slang` support. Tested on Linux with Clang 23.1.7 and
SPIR-V Tools 2026.5. Use a fresh output directory and trusted PATH.

```sh
python -B -m dev.targets.specialized --slangc vcpkg_installed/x64-linux/tools/shader-slang/slangc --output build/specialized
python -B -m unittest dev.targets.test_specialized
```

`report.json` records the commands and results. See `checks` for verdicts:
the raw commands for expected rejections record exit 1 and `failed`.
Any failed check makes the command exit nonzero. Preserve logs and generated
files with the report. Paths can be machine-specific.

* `hpp` and `cuh` use `interface.slang` to export a struct and function.
  Clang checks field types, layout and signature, then must reject offset 0
  for `count`. HPP includes the installed prelude. CUH checks the generated
  declarations in CUDA device mode with a minimal replacement for the prelude;
  this leaves SDK compatibility, linking and runtime behavior untested.
* `spirv-asm` uses `wgsl/sequence.slang`. Both the original assembly and
  a scalar multiply with a vector result must assemble. Vulkan 1.2 validation
  must accept only the original.
* `slangvm` checks the same shader's kernel-only envelope, RIFF section
  bounds, nested IR/AST fossil headers and trailer, and rejects a zero RIFF
  length. It does not verify the digest, deserialize modules or test VM semantics.

This standalone probe only consumes local fixtures and its own fresh outputs.
It never runs a generated program or shader.
