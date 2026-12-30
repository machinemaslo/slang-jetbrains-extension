# Native DirectX probe

Run from the repository root in an **x64 Visual Studio Developer PowerShell**
on Windows 10/11 with MSVC, a recent Windows SDK, Python 3.10+ and the pinned
`slangc.exe` on PATH. Make x64 `dxcompiler.dll` and `dxil.dll` available beside
Slang or on PATH. FXC uses `d3dcompiler_47.dll`. Put SDK `dxc.exe` and `fxc.exe`
on PATH for independent disassembly. Use only the trusted repository fixture.

```powershell
python -B -c "from dev.targets.windows import probe"
cl /nologo /std:c++17 /EHsc /W4 /Zs dev\targets\windows\warp.cpp
python -B -c "import json, shutil; from pathlib import Path; from dev.targets.windows import probe; r = probe(Path(shutil.which('slangc.exe')), Path('build/directx'), Path('dev/playground/renderdoc/fill.comp.slang')); print(json.dumps(r, indent=2)); raise SystemExit(any(v['status'] != 'passed' for v in r.values() if isinstance(v, dict)))"
```

The last command requires every stage, including optional dump tools. Inspect
`build/directx/directx-*/windows.json`, command logs and binaries for details.
`missing` covers unavailable prerequisites and skipped dependent stages;
`failed` records unsuccessful attempts or mismatches. A DLL can compile a
shader even when its corresponding dump executable is absent.

Slang invokes FXC for SM5 DXBC and DXC for SM6 DXIL. The probe hashes both
reported DLLs and requires both SDK compilers to reject an undeclared identifier.
The negative compile's expected failure is nested under the rejection result.
The Python checks inspect
container ranges, executable type, profile and DXIL bitcode framing. These
checks and disassembly do not establish full validator acceptance. WARP device
creation runs independently of compilation. With a checked artifact, each API
dispatches one group and synchronously reads back `Tile` at `u0`. Look for
`WARP_READY`, `Tile: 2 3 4 5 6 7` and `READBACK_OK` in each WARP log.
Only this fixture's `b0`/`b1` bindings, stride 24 and offsets 0/4/20 are tested.
