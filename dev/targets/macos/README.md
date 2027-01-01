# Native Metal check

From the repository root on macOS, select Xcode with the macOS SDK and Metal
Toolchain installed. Use a trusted Slang compiler and the checked-in shader.
Check both sources first:

```sh
python3 -B -m unittest dev.targets.test_macos
xcrun --sdk macosx clang -fobjc-arc -fsyntax-only dev/targets/macos/check_fill.m
```

To compile and run one workgroup on the default Metal device:

```sh
SLANGC="$(command -v slangc)" SLANG_METAL_RUN=1 python3 -B - <<'PY'
import json, os
from pathlib import Path
from dev.targets.macos import probe

result = probe(Path(os.environ["SLANGC"]), Path("build/metal"),
               Path("dev/playground/renderdoc/fill.comp.slang"))
print(json.dumps(result, indent=2))
assert all(result[key]["status"] == "passed" for key in ("generation", "tools", "compile", "runtime"))
PY
```

Each run writes `build/metal/macos.json` with command diagnostics and stores
artifacts under a fresh `build/metal/metal-*` directory. `compile` requires AIR,
a linked library with the MTLB signature and all three checks below:

* `layout` checks Slang Metal reflection for `main` compute (1×1×1),
  tiles/settings/material at buffer indices 0/1/2, their record sizes
  (24/8/16 bytes) and all field offsets and widths. `layout.buffers` summarizes
  the results. This describes Slang's layout; it does not measure GPU memory.
* `negative-entry` requires Slang to reject `missingMetalEntry`.
* `negative-metal` requires Apple's compiler to reject a copy of the generated
  MSL with a deliberately false assertion that `sizeof(float4) == 12`.
  Both controls require a matching error diagnostic and no output artifact.

Dispatch requires `SLANG_METAL_RUN=1` and a snapshot matching `FILL_SHA256`
in `macos.py`. Review any fixture change and its bounds before updating the
digest. Use trusted tools and a private output directory. The runner checks
pipeline buffer indices and access, reads six packed floats `2 4 5 6 7 -3`
and checks the remaining output bytes for unexpected writes. It exercises one
record, without measuring array stride.

During fresh recipe 3 collection, `run.py` also checks Slang's metallib and
its assembly against a native dump. After those checks pass, the probe compares
the common MSL with its regenerated source, allowing the source path in line
directives to differ, and compiles the common MSL. Successful Apple-linked
readback triggers a second readback from `common/fill.metallib`, recorded as
`library-runtime`. The standalone invocation above only uses its own outputs.

For a compiler-only run, omit `SLANG_METAL_RUN=1` and remove `"runtime"` from
the assertion. Runtime should be `unavailable`, as it should on a host without
a default Metal device (runner exit 77) or without clang. CI requires
`compile`, `runtime` and `library-runtime` to pass. An unavailable device
blocks the check. A refused fixture, runner build failure, dispatch timeout or incorrect
readback is `failed`. For a negative check, pass a nonexistent compiler path:
generation, compile and runtime should be `unavailable` while Xcode detection
still runs. Passing a file with invalid Slang syntax should fail generation.
