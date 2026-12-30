# Slang playground

## Try Code Vision and inspections

Open `checks/` in the Project window. These files are independent of the main example and need no capture. Hover over the marked code, try the suggested edit and undo it to repeat.

| File | What to look for |
| --- | --- |
| `usage-counts.slang` | Click **1 Usage** beside `adjust` or **2 Usages** beside `curve`. Remove one call to `curve` and watch its count change. |
| `arithmetic.slang` | Integer division, zero normalization, an impossible `saturate` comparison and an overwritten assignment. |
| `texture.slang` | A negative mip level in `Load`. |
| `outputs.slang` | Two vertex outputs claim `SV_Position`. Press **Alt+Enter → Show conflicting outputs** to see both in Find. |
| `barrier.slang` | Only lane zero reaches a group barrier. |
| `layout.slang` | The shader expects a 32-byte stride and offset 16. Use **Alt+Enter** to visit the 16-byte stride and offset 4 assertions in `particle.hpp`. |
| `packing.slang` | Compare the padding before and after moving `radius` immediately below `center` (48 → 32 bytes per light). |

For compiler errors, temporarily misspell `adjust` at its call site and save. Check **Problems**, then undo and save. For naming and unused-symbol checks, open `main.slang` and inspect `sample_material` and `unusedLocal`.

## Explore the project without a capture

Open `renderdoc/fill.comp.slang` and hover over `settings` and `material`. Both declarations are global variables of type `ConstantBuffer<T>`. Compare **Storage: push constant** with **Storage: uniform buffer**. With `slangd` running, try the same hovers inside `main`.

1. Press **Shift** twice and search for `previewFragment`. Open the fragment entry point in `main.slang`.
2. Enable **Project → ⋮ → Appearance → Members** and expand `main.slang`. Compare its two entry points with the declarations in **File Structure**. Turn **Members** off and check that **File Structure** still lists both entries.
3. Open `lighting-options.slangh` and click **1 Dependent File**. Follow the include to `lighting.slang`, then follow its dependency hint to `import lighting;` in `main.slang`.
4. Click **Shaders Using This File** in the header. With `slangd` running, use **Find Usages** on `shadeSurface` in `lighting.slang`. Both `main` and `previewFragment` call it directly, so there is no separate **Affected Shaders** hint.

## Build and validate without a capture

1. In a trusted project, click the gutter icon beside `previewFragment` and choose **Compile**. Check the output path in **Build**.
2. Open **Build → Shader Build Settings…**. Duplicate the default variant, name it `Multisample`, add `PREVIEW_QUALITY=2` under **Macros**, and apply.
3. Open `lighting-options.slangh` and choose **Build → Compile Affected Shaders**. Check the compute and fragment results in **Build**.
4. Leave **Automatic Validation** at **On save**. In `lighting.slang`, change `return result * 0.25;` to `return missingColor;` and save. Follow the error in **Problems**, undo the edit and save again. Check that the error clears, then restore the default variant.
5. With `Default` active, add `#if PREVIEW_QUALITY == 2`, `return missingColor;` and `#endif` on separate lines above the return. Choose **Build → Validate All Shader Variants**. In **Build**, check which configuration failed. Use the Slang status bar selector to switch to `Multisample`, correct the error and rerun validation. Undo the temporary lines when finished.

## Try the GPU hints

In the sandbox IDE, use **Find Action → Import RenderDoc Captures** and select
`renderdoc/extended.rdc`. Import only this frame for the following checks.

1. Open `renderdoc/fill.comp.slang`. Hover over `tiles` and check the buffer's
   480-byte size, 10 elements and 48-byte stride.
2. Place the caret on `Tile` and choose **Alt+Enter → Show Memory Layout**.
   Check the offsets and padding.
3. Use **Go to Consumers** on `tiles` to follow the verified resource links.
4. Open `renderdoc/blend.frag.slang`. Click **Preview** above `main`, change
   `tile.weight` to `0.0` in the return expression, compare the result, then undo.

Without a capture, use **Go to Producer** on `gDirectTexture` in
`renderdoc/tonemap.frag.slang`. The checked-in trace links it to `directEmission`
in `resolve.frag.slang`. `sky` is intentionally unconsumed.

## Other editor checks

| Open | Try |
| --- | --- |
| `main.slang` | Hover dual Vulkan/DirectX bindings. Rename `shadeSurface` across files. Try naming fixes, spelling, documentation, unused symbols and reformatting. |
| `lighting.slang` | Edit `PREVIEW_QUALITY` in `lighting-options.slangh` and check inactive branches before saving. |
| `implementing/` | Switch between declarations and implementations, including overloads, generics and the intentionally disconnected pair. |
| `slang-only/` | Explore custom derivatives, higher-order functions, packed colors, wave operations and CUDA dispatch. |

## Generate the capture on Linux

From the plugin repository root:

```sh
python3 dev/renderdoc/run.py --validate --extended
./gradlew runPlugin
```

The runner builds the example, checks the trace and writes `frame.rdc` and
`extended.rdc` under `build/renderdoc`. `runPlugin` and `runPluginCLion` copy
only the extended capture into the playground when available. The example
renders one frame and exits; it does not demonstrate application hot reload.

Building requires Vulkan 1.3, Vulkan-Hpp, the loader and validation layers,
RenderDoc (`qrenderdoc`, `renderdoccmd`, `renderdoc_app.h`), CMake, Ninja,
a C++20 compiler, Python 3 and `slangc` on PATH or in the repository's Linux vcpkg installation.
