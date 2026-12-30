# Native Metal check

From the repository root on macOS, select Xcode with the macOS SDK and Metal
Toolchain installed. Use a trusted Slang compiler and the checked-in shader.
Check both sources first:

```sh
python3 -m py_compile dev/targets/macos.py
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
artifacts under a fresh `build/metal/metal-*` directory. The runtime check expects the
fixture's buffers at indices 0/1/2 (tiles/settings/material) and six packed
floats `2 4 5 6 7 -3`. A compiler layout change requires review. This checks
one record, without measuring array stride.

For a compiler-only run, omit `SLANG_METAL_RUN=1` and remove `"runtime"` from
the assertion. Runtime should be `unavailable`, as it should on a host without
a default Metal device. For a negative check, pass a nonexistent compiler path:
generation, compile and runtime should be `unavailable` while Xcode detection
still runs. Passing a file with invalid Slang syntax should fail generation.
