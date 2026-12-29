# Slang playground

## Try the GPU hints

In the sandbox IDE, use **Find Action → Import RenderDoc Captures** and select
`renderdoc/extended.rdc`. Import only this frame for the following checks.

1. Open `renderdoc/fill.comp.slang`. Click **Dispatch** above `main`. Look for
   `scale = 0.25` and `weight = 0.5` in `FillSettings`.
2. Click **Bindings** above `tiles`. Record 0 shows the same scale and weight
   and a red tint. Change the record number and watch the inlays in `Tile`.
   Only record 0 is written by this dispatch.
3. Click **Resource History** above `tiles` to inspect the dispatch and three
   subsequent draws. **Consumers** navigates to verified declarations. One draw
   uses a stripped shader, so it may appear in history without a source link.
4. Open `renderdoc/blend.frag.slang`. Select a **Draw**, then inspect `light`
   to see the texture thumbnail. Try **Live Shader Preview**, change `tile.weight`
   to `0.0` in the return expression, compare the result, then undo.
5. Use **Clear Event Selection** to hide the values.

Without a capture, use **Go to Declaration** on `gDirectTexture` in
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
