# Slang playground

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
